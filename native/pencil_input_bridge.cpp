#include <linux/input.h>
#include <linux/uinput.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <fcntl.h>
#include <dirent.h>
#include <poll.h>
#include <signal.h>
#include <unistd.h>
#include <errno.h>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <string>
#include <vector>
#include <chrono>

static constexpr const char* STATE_DIR   = "/data/local/tmp/opd2413_pencil";
static constexpr const char* FIFO_PATH   = "/data/local/tmp/opd2413_pencil/events.fifo";
static constexpr const char* LOG_PATH    = "/data/local/tmp/opd2413_pencil/gesture.log";
static constexpr const char* VDEV_NAME   = "Xiaomi Focus Pen Pro";
static constexpr const char* ROTARY_NAME = "OnePlus Pencil Scroll";
static constexpr size_t MAX_LOG_BYTES    = 65536;

// HyperOS 4 Generic.kl scan codes -> Android KeyCodes:
// 262 -> BUTTON_7 (194 = KEY_PINCH)
// 263 -> BUTTON_8 (195 = KEY_DOUBLE_TAP)
// 264 -> BUTTON_9 (196 = KEY_SLIDE_UP)
// 265 -> BUTTON_10 (197 = KEY_SLIDE_DOWN)
static constexpr int SCAN_PINCH      = 262;
static constexpr int SCAN_DOUBLE_TAP = 263;
static constexpr int SCAN_SLIDE_UP   = 264;
static constexpr int SCAN_SLIDE_DOWN = 265;

static volatile sig_atomic_t g_running = 1;
static int g_uinput_fd = -1;
static int g_rotary_fd = -1;
static int g_fifo_fd = -1;
static int g_log_fd = -1;
static bool g_slide_enabled = true;

struct GrabbedDev {
    std::string path;
    std::string name;
    int fd = -1;
    bool grabbed = false;
    int hi_res_acc = 0;
    int64_t last_rel_wheel_ms = 0;
    int64_t last_slide_ms = 0;
    int64_t last_double_tap_ms = 0;
};

static std::vector<GrabbedDev> g_devs;

static int64_t now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

static void on_sig(int) {
    g_running = 0;
}

static void log_msg(const char* fmt, ...) {
    struct stat st;
    if (g_log_fd >= 0 && fstat(g_log_fd, &st) == 0 && static_cast<size_t>(st.st_size) > MAX_LOG_BYTES) {
        ftruncate(g_log_fd, 0);
        lseek(g_log_fd, 0, SEEK_SET);
    }
    if (g_log_fd < 0) {
        g_log_fd = open(LOG_PATH, O_WRONLY | O_CREAT | O_APPEND, 0644);
        if (g_log_fd >= 0) fchmod(g_log_fd, 0644);
    }
    time_t t = time(nullptr);
    struct tm tmv;
    localtime_r(&t, &tmv);
    char hdr[64];
    int hlen = snprintf(hdr, sizeof(hdr), "%02d-%02d %02d:%02d:%02d ",
                        tmv.tm_mon + 1, tmv.tm_mday, tmv.tm_hour, tmv.tm_min, tmv.tm_sec);
    char body[512];
    va_list ap;
    va_start(ap, fmt);
    int blen = vsnprintf(body, sizeof(body), fmt, ap);
    va_end(ap);
    if (blen < 0) blen = 0;
    if (blen >= (int)sizeof(body)) blen = sizeof(body) - 1;
    std::string line = std::string(hdr, hlen) + std::string(body, blen) + "\n";
    if (g_log_fd >= 0) {
        ssize_t ignored = write(g_log_fd, line.data(), line.size());
        (void)ignored;
    }
}

static bool emit_ev(int fd, uint16_t type, uint16_t code, int32_t value) {
    struct input_event ev {};
    ev.type = type;
    ev.code = code;
    ev.value = value;
    return write(fd, &ev, sizeof(ev)) == (ssize_t)sizeof(ev);
}

static void send_key_tap(int scan_code, const char* label) {
    if (g_uinput_fd < 0) return;
    bool ok = emit_ev(g_uinput_fd, EV_KEY, scan_code, 1)
           && emit_ev(g_uinput_fd, EV_SYN, SYN_REPORT, 0);
    usleep(35000);
    ok = ok && emit_ev(g_uinput_fd, EV_KEY, scan_code, 0)
            && emit_ev(g_uinput_fd, EV_SYN, SYN_REPORT, 0);
    log_msg("INJECT %s (scan=%d) ok=%d", label, scan_code, ok ? 1 : 0);
}

static bool setup_uinput() {
    g_uinput_fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (g_uinput_fd < 0) {
        log_msg("ERROR: open /dev/uinput failed: %s", strerror(errno));
        return false;
    }
    ioctl(g_uinput_fd, UI_SET_EVBIT, EV_KEY);
    ioctl(g_uinput_fd, UI_SET_EVBIT, EV_SYN);

    int keys[] = {
        SCAN_PINCH, SCAN_DOUBLE_TAP, SCAN_SLIDE_UP, SCAN_SLIDE_DOWN,
        BTN_STYLUS, BTN_STYLUS2, KEY_PAGEUP, KEY_PAGEDOWN
    };
    for (int k : keys) {
        ioctl(g_uinput_fd, UI_SET_KEYBIT, k);
    }

    struct uinput_setup us {};
    us.id.bustype = BUS_BLUETOOTH;
    us.id.vendor  = 0x0022;
    us.id.product = 0x5081;
    us.id.version = 1;
    strncpy(us.name, VDEV_NAME, UINPUT_MAX_NAME_SIZE - 1);

    if (ioctl(g_uinput_fd, UI_DEV_SETUP, &us) < 0 || ioctl(g_uinput_fd, UI_DEV_CREATE) < 0) {
        log_msg("ERROR: UI_DEV_SETUP/CREATE failed: %s", strerror(errno));
        close(g_uinput_fd);
        g_uinput_fd = -1;
        return false;
    }
    log_msg("uinput created: '%s' (0x0022:0x5081)", VDEV_NAME);
    return true;
}

static void send_rotary_scroll(int32_t delta) {
    if (g_rotary_fd < 0 || delta == 0) return;
    bool ok = emit_ev(g_rotary_fd, EV_REL, REL_WHEEL, delta)
           && emit_ev(g_rotary_fd, EV_SYN, SYN_REPORT, 0);
    log_msg("ROTARY_SCROLL delta=%d ok=%d", delta, ok ? 1 : 0);
}

static bool setup_rotary_uinput() {
    g_rotary_fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (g_rotary_fd < 0) {
        log_msg("WARN: open /dev/uinput for rotary failed: %s", strerror(errno));
        return false;
    }
    ioctl(g_rotary_fd, UI_SET_EVBIT, EV_REL);
    ioctl(g_rotary_fd, UI_SET_EVBIT, EV_SYN);
    ioctl(g_rotary_fd, UI_SET_RELBIT, REL_WHEEL);

    struct uinput_setup us {};
    us.id.bustype = BUS_VIRTUAL;
    us.id.vendor  = 0x22d9;
    us.id.product = 0x386b;
    us.id.version = 1;
    strncpy(us.name, ROTARY_NAME, UINPUT_MAX_NAME_SIZE - 1);

    if (ioctl(g_rotary_fd, UI_DEV_SETUP, &us) < 0 || ioctl(g_rotary_fd, UI_DEV_CREATE) < 0) {
        log_msg("WARN: rotary UI_DEV_SETUP/CREATE failed: %s", strerror(errno));
        close(g_rotary_fd);
        g_rotary_fd = -1;
        return false;
    }
    log_msg("rotary uinput created: '%s' (0x22d9:0x386b)", ROTARY_NAME);
    return true;
}

static bool contains_ci(const std::string& s, const char* needle) {
    size_t nlen = strlen(needle);
    if (s.size() < nlen) return false;
    for (size_t i = 0; i + nlen <= s.size(); i++) {
        bool match = true;
        for (size_t j = 0; j < nlen; j++) {
            char a = s[i + j];
            char b = needle[j];
            if (a >= 'A' && a <= 'Z') a += 32;
            if (b >= 'A' && b <= 'Z') b += 32;
            if (a != b) { match = false; break; }
        }
        if (match) return true;
    }
    return false;
}

static bool is_already_grabbed(const std::string& path) {
    for (const auto& d : g_devs) {
        if (d.path == path) return true;
    }
    return false;
}

static void scan_input_devices() {
    DIR* dir = opendir("/dev/input");
    if (!dir) return;
    struct dirent* ent;
    while ((ent = readdir(dir)) != nullptr) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        std::string path = std::string("/dev/input/") + ent->d_name;
        if (is_already_grabbed(path)) continue;

        int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK);
        if (fd < 0) continue;

        char name_buf[256] = {};
        ioctl(fd, EVIOCGNAME(sizeof(name_buf) - 1), name_buf);
        std::string name(name_buf);

        if (name == VDEV_NAME || name == "Xiaomi Stylus TouchFilm" || name == ROTARY_NAME) {
            close(fd);
            continue;
        }

        struct input_id id {};
        ioctl(fd, EVIOCGID, &id);
        if ((id.vendor == 0x0022 && id.product == 0x5081) ||
            (id.vendor == 0x22d9 && id.product == 0x386b)) {
            close(fd);
            continue;
        }
        bool match = (id.vendor == 0x22d9 && id.product == 0x386a) || contains_ci(name, "pencil");
        if (!match) {
            close(fd);
            continue;
        }

        GrabbedDev gd;
        gd.path = path;
        gd.name = name;
        gd.fd = fd;
        int grab_rc = ioctl(fd, EVIOCGRAB, 1);
        gd.grabbed = (grab_rc == 0);
        log_msg("GRAB %s name='%s' vid=0x%04x pid=0x%04x grab_rc=%d",
                path.c_str(), name.c_str(), id.vendor, id.product, grab_rc);
        g_devs.push_back(gd);
    }
    closedir(dir);
}

static void handle_fifo_line(const std::string& line) {
    if (line.empty()) return;
    log_msg("FIFO: %s", line.c_str());
    if (line == "DOUBLE_TAP") {
        send_key_tap(SCAN_DOUBLE_TAP, "DOUBLE_TAP");
    } else if (line == "SLIDE_UP") {
        send_key_tap(SCAN_SLIDE_UP, "SLIDE_UP");
    } else if (line == "SLIDE_DOWN") {
        send_key_tap(SCAN_SLIDE_DOWN, "SLIDE_DOWN");
    } else if (line == "SINGLE_CLICK") {
        send_key_tap(SCAN_PINCH, "SINGLE_CLICK_PINCH");
    } else if (line == "SLIDE_ENABLE 0") {
        g_slide_enabled = false;
        log_msg("SLIDE_ENABLED=0");
    } else if (line == "SLIDE_ENABLE 1") {
        g_slide_enabled = true;
        log_msg("SLIDE_ENABLED=1");
    } else if (line == "LONG_DOWN" || line == "LONG_UP") {
        // Logged for diagnostics
    }
}

static void handle_hid_event(GrabbedDev& d, const struct input_event& ev) {
    if (ev.type == EV_SYN) return;
    log_msg("HID %s (%s): type=%u code=%u value=%d",
            d.path.c_str(), d.name.c_str(), ev.type, ev.code, ev.value);
    int64_t t = now_ms();

    if (ev.type == EV_REL && ev.code == REL_WHEEL && ev.value != 0) {
        d.last_rel_wheel_ms = t;
        d.hi_res_acc = 0;
        if (g_slide_enabled) {
            send_rotary_scroll(ev.value);
            if (t - d.last_slide_ms >= 180) {
                d.last_slide_ms = t;
                if (ev.value > 0) send_key_tap(SCAN_SLIDE_UP, "HID_REL_WHEEL_UP");
                else send_key_tap(SCAN_SLIDE_DOWN, "HID_REL_WHEEL_DOWN");
            }
        }
    } else if (ev.type == EV_REL && ev.code == REL_WHEEL_HI_RES && ev.value != 0) {
        if (t - d.last_rel_wheel_ms > 200) {
            d.hi_res_acc += ev.value;
            if (d.hi_res_acc >= 120) {
                d.hi_res_acc = 0;
                if (g_slide_enabled) {
                    send_rotary_scroll(1);
                    if (t - d.last_slide_ms >= 180) {
                        d.last_slide_ms = t;
                        send_key_tap(SCAN_SLIDE_UP, "HID_HI_RES_UP");
                    }
                }
            } else if (d.hi_res_acc <= -120) {
                d.hi_res_acc = 0;
                if (g_slide_enabled) {
                    send_rotary_scroll(-1);
                    if (t - d.last_slide_ms >= 180) {
                        d.last_slide_ms = t;
                        send_key_tap(SCAN_SLIDE_DOWN, "HID_HI_RES_DOWN");
                    }
                }
            }
        }
    } else if (ev.type == EV_KEY && ev.value == 1) {
        if (ev.code == KEY_F21) {
            if (t - d.last_double_tap_ms >= 300) {
                d.last_double_tap_ms = t;
                send_key_tap(SCAN_DOUBLE_TAP, "HID_KEY_F21_DOUBLE_TAP");
            }
        } else if (ev.code == KEY_UP || ev.code == KEY_PAGEUP || ev.code == KEY_VOLUMEUP) {
            send_key_tap(SCAN_SLIDE_UP, "HID_KEY_UP");
        } else if (ev.code == KEY_DOWN || ev.code == KEY_PAGEDOWN || ev.code == KEY_VOLUMEDOWN) {
            send_key_tap(SCAN_SLIDE_DOWN, "HID_KEY_DOWN");
        }
    }
}

int main() {
    signal(SIGTERM, on_sig);
    signal(SIGINT, on_sig);
    signal(SIGHUP, on_sig);
    signal(SIGPIPE, SIG_IGN);

    mkdir(STATE_DIR, 0755);
    mkfifo(FIFO_PATH, 0666);
    chmod(FIFO_PATH, 0666);

    log_msg("pencil_input_bridge starting (pid=%d)", getpid());
    setup_rotary_uinput();
    usleep(100000);
    if (!setup_uinput()) {
        return 1;
    }

    g_fifo_fd = open(FIFO_PATH, O_RDWR | O_NONBLOCK);
    if (g_fifo_fd < 0) {
        log_msg("ERROR: open FIFO failed: %s", strerror(errno));
    }

    scan_input_devices();
    int64_t last_scan_ms = now_ms();
    std::string fifo_buf;

    while (g_running) {
        int64_t t = now_ms();
        if (t - last_scan_ms >= 1000) {
            scan_input_devices();
            last_scan_ms = t;
        }

        std::vector<struct pollfd> pfds;
        if (g_fifo_fd >= 0) {
            pfds.push_back({g_fifo_fd, POLLIN, 0});
        }
        for (const auto& d : g_devs) {
            pfds.push_back({d.fd, POLLIN, 0});
        }

        int rc = pfds.empty() ? 0 : poll(pfds.data(), pfds.size(), 500);
        if (pfds.empty()) {
            usleep(500000);
            continue;
        }
        if (rc <= 0) continue;

        size_t idx = 0;
        if (g_fifo_fd >= 0) {
            if (pfds[idx].revents & POLLIN) {
                char buf[512];
                ssize_t n;
                while ((n = read(g_fifo_fd, buf, sizeof(buf))) > 0) {
                    fifo_buf.append(buf, n);
                    size_t pos;
                    while ((pos = fifo_buf.find('\n')) != std::string::npos) {
                        std::string line = fifo_buf.substr(0, pos);
                        if (!line.empty() && line.back() == '\r') line.pop_back();
                        fifo_buf.erase(0, pos + 1);
                        handle_fifo_line(line);
                    }
                }
            }
            idx++;
        }

        for (size_t i = 0; i < g_devs.size(); ) {
            short rev = pfds[idx + i].revents;
            bool drop = false;
            if (rev & (POLLERR | POLLHUP | POLLNVAL)) {
                drop = true;
            } else if (rev & POLLIN) {
                struct input_event ev {};
                ssize_t n;
                while ((n = read(g_devs[i].fd, &ev, sizeof(ev))) == (ssize_t)sizeof(ev)) {
                    handle_hid_event(g_devs[i], ev);
                }
                if (n < 0 && errno != EAGAIN && errno != EWOULDBLOCK) {
                    drop = true;
                }
            }
            if (drop) {
                if (g_devs[i].grabbed) {
                    log_msg("UNGRAB %s (%s)", g_devs[i].path.c_str(), g_devs[i].name.c_str());
                    ioctl(g_devs[i].fd, EVIOCGRAB, 0);
                } else {
                    log_msg("CLOSE %s (%s)", g_devs[i].path.c_str(), g_devs[i].name.c_str());
                }
                close(g_devs[i].fd);
                g_devs.erase(g_devs.begin() + i);
                continue;
            }
            i++;
        }
    }

    for (auto& d : g_devs) {
        if (d.grabbed) {
            ioctl(d.fd, EVIOCGRAB, 0);
        }
        close(d.fd);
    }
    g_devs.clear();
    if (g_fifo_fd >= 0) close(g_fifo_fd);
    if (g_rotary_fd >= 0) {
        ioctl(g_rotary_fd, UI_DEV_DESTROY);
        close(g_rotary_fd);
        g_rotary_fd = -1;
    }
    if (g_uinput_fd >= 0) {
        ioctl(g_uinput_fd, UI_DEV_DESTROY);
        close(g_uinput_fd);
        g_uinput_fd = -1;
    }
    log_msg("pencil_input_bridge stopped");
    if (g_log_fd >= 0) close(g_log_fd);
    return 0;
}
