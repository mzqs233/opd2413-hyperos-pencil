# OPD2413 HyperOS 4 手写笔完整适配方案

将 **OnePlus Pencil Pro（一加智能手写笔 Pro，`0x22d9:0x386a`）** 深度适配到运行于 **一加平板 2 Pro（`OPD2413 / 24926`）** 上的 **Xiaomi HyperOS 4 DSU** 系统，在底层与系统交互层将其伪装为 **Xiaomi Focus Pen Pro（`P81C`，`0x0022:0x5081`，版本 `8`）**。

本方案由两部分组成：
- **KernelSU 模块（`v1.2.12`）**：核心驱动桥接、真 16,384 级压感模式、蓝牙显示名自动伪装、磁吸弹窗（含关蓝牙磁吸「点击连接」提醒）、滑动手势、官方震动策略与 `PencilEngine` 修复（无需 LSPosed 即可独立运行）。
- **LSPosed 辅助模块（`v1.0.1`）**：可选组件，用于伪装触控笔固件版本为 `9.9.9`，解锁设置页「上下滑动」开关 UI 并离线拦截 OTA 误推送。

---

## ✨ 已实现功能

### 1. 基础书写、真 16,384 级压感、蓝牙改名与 BLE HOGP 通道
- 通过 `/dev/mipp_pen0` 解除 HyperOS 4 对非小米笔的 HOGP 通道限制，支持正常书写、压感、磁吸配对与 120Hz 刷新率切换。
- `v1.2.9` 将 `/proc/touchpanel/pencil_connected` 映射对齐 ColorOS 17 `IPeManager` 官方表（`4d4503*` → `mode=3`，取代旧款 `mode=2`），实测解锁真 14-bit **16,384 级压感**（原始 `ABS_PRESSURE` 由 `gcd=4` 变为 `gcd=1`、`mod 4` 四余数均匀分布，活跃报点率中位数 ≈ **238Hz**）。
- `v1.2.10` 在 `PencilBond` 配对/启动时自动调用 `BluetoothDevice.setAlias("Xiaomi Focus Pen Pro")` 修改系统蓝牙列表显示名（保留底层 `getName()` 为 `OnePlus Pencil Pro` 以防小米 OOB 服务抢占 GATT，并尊重用户自定义别名）。

### 2. 极速磁吸充电弹窗、离吸附电量卡片与关蓝牙「点击连接」提醒
- 通过 `STYLUS_STATE_SOC` / `STYLUS_BATTERY_NOTIFY` 与自适应轮询（活跃 `0.5s` / 二次防抖 `0.25s` / 磁吸 `1s`），实现磁吸后极速弹出 ⚡ 充电卡片、离吸附后弹出电量卡片。
- `v1.2.11` 还原小米官方 `MiuiBleOobHelperService` 行为：蓝牙关闭时磁吸吸附手写笔，自动发送 `STYLUS_STATE_SOC`（`state=4, connect=0`）唤起顶部原生「点击连接」悬浮胶囊卡片；点击后由系统 `SecurityCore` 一键开启蓝牙并显示「正在连接」，模块待蓝牙就绪后自动完成配对/回连，并平滑切换为原生充电卡片（若未配对且配对失败则切换为原生连接失败卡片）。
- `v1.2.12` 修复 KernelSU 热重载时 `service.sh` 留在管理器 app cgroup 中导致切回后台被 Cached App Freezer 冻结的问题（主动逃逸至根 cgroup），并兼容 Android 17 `dumpsys bluetooth_manager` 的 `State: ON` 输出格式。

### 3. 无鼠标全局上下滑动手势
- `pencil_input_bridge` 使用 `EVIOCGRAB` 接管手写笔原生滚动输入，创建纯滚轮虚拟设备 `OnePlus Pencil Scroll`（`ROTARY_ENCODER`）并桥接 `KEYCODE_196/197` TouchFilm 事件，彻底消除屏幕上的鼠标光标，支持抖音、微信、小红书、阅读器等场景上下滑动。

### 4. 100% 镜像小米官方手势震动策略
- 通过读取 `system` logcat 中的 `MiuiStylusBleHelper` 指令（`cmd:3002, value:<3|4>, extend value:<strength>`），经由 `PencilBond` 的 `VibBridge` 守护线程向一加笔发送马达指令（`2c 92 01 02 ff 02`），与官方 **Xiaomi Focus Pen Pro (`P81C`)** 震动策略完全一致：
  - 息屏或游戏模式下不震动；
  - 双击（`value=3`）与滑动（`value=4`）仅在前台应用支持且对应开关开启时触发，写字时不误震；
  - 内置 `90ms` 限流防抖。

### 5. 修复小米笔记 / 小米创作 / FreeNotes 双击换笔刷
- 在 HyperOS 4 DSU 中 `mi_ext` 并入了 `/product`，导致 `/mi_ext/product/etc/cust_features` 为空、`CustFeatureResolveHelper` 读取不到 `support_pencil_engine=true`。
- 模块在 `post-fs-data.sh` 阶段仅将 `/product/etc/cust_features`（以及可选的 `/product/opcust`）bind-mount 到 `/mi_ext/product/etc/cust_features`，使 `HyperOSCustFeatureResolve` 正确返回 `support_pencil_engine=1`、`config_pencil_engine_param=2136,3200,11.2`，恢复 `com.xiaomi.touchservice/.pencilengine.PencilEngineManagerService` 与小米笔记、小米创作、FreeNotes 的完整适配。

### 6. 固件版本 `9.9.9` 伪装与 OTA 拦截（LSPosed 模块）
- Hook `com.xiaomi.bluetooth` 内的两处服务：
  - `MiuiBleOobHelperService`（通过 `mMessengerHandle` 动态定位内部 `Handler`）：在未连接真小米笔且 `setting_stylus_version > 0` 时，拦截 `msg.what=300` 并直接回传 `msg.what=301`（`vid="34"`、`pid="20609"`、`version="9.9.9"`、`deviceName="Xiaomi Focus Pen Pro"`、`battery="100"`），解锁设置中「上下滑动」开关；同时拦截 `msg.what=200` 禁止对一加笔执行小米 OTA/DFU 刷写。
  - `StylusOtaService`（动态定位内部 `Handler`）：拦截 `version="9.9.9"` 的 `msg.what=400` 更新检查，离线回传 `msg.what=401`（`checkResult=210`、`remoteVersion="9.9.9"`），显示「已是最新版本」。
- 不干涉 `msg.what=3002`，与 `opd2413_hyperos_pencil v1.2.12` 官方震动策略完全兼容。

---

## 📁 仓库目录结构

```text
.
├── ksu-module/                 # KernelSU 模块本体 (v1.2.12)
│   ├── module.prop
│   ├── customize.sh
│   ├── post-fs-data.sh         # 启动早期挂载 /mi_ext/product/etc/cust_features
│   ├── service.sh              # 守护进程、震动日志桥接与磁吸电量卡片
│   ├── action.sh
│   ├── skip_mount
│   ├── pencil-bond.jar         # 编译好的 PencilBond DEX jar
│   └── bin/
│       └── pencil_input_bridge # arm64 静态/NDK 输入桥接二进制
├── native/
│   └── pencil_input_bridge.cpp # C++ 输入桥接源码 (EVIOCGRAB / uinput ROTARY_ENCODER)
├── pencil-bond/
│   ├── src/PencilBond.java     # BLE GATT 通信、充电状态与震动指令桥接源码
│   └── stubs/                  # 编译用 Android API stubs
└── lsposed-fwspoof/            # 可选 LSPosed 模块源码 (v1.0.1)
    ├── src/com/opd2413/pencil/fwspoof/MainHook.java
    ├── stubs/                  # 编译用 Xposed / Android API stubs
    ├── build_apk.py            # 纯 Python 生成二进制 AndroidManifest.xml / resources.arsc 并打包 APK
    └── signer/ApkV2Signer.java # 纯 JDK APK Signature Scheme v2 签名工具
```

---

## 🚀 安装与使用

### 方式一：直接使用 Release 预编译包（推荐）
前往 [GitHub Releases](https://github.com/mzqs233/opd2413-hyperos-pencil/releases/tag/v1.2.12) 下载：
1. **`opd2413-hyperos-pencil-v1.2.12.zip`**
   - 在 KernelSU 管理器中刷入并重启一次 DSU（确保 `post-fs-data.sh` 在 `system_server` 启动前挂载 `cust_features`）。
2. **`opd2413-pencil-fwspoof-v1.0.1.apk`**（可选，需 Zygisk + LSPosed）
   - 安装 APK 后，打开 **LSPosed 管理器 → 模块 → 启用「OPD2413 触控笔固件伪装」**。
   - 确认作用域已勾选 **小米蓝牙（`com.xiaomi.bluetooth`）**。
   - 重启 `com.xiaomi.bluetooth` 作用域（或重启系统）即可在「设置 → 触控笔」看到 `Xiaomi Focus Pen Pro`、固件版本 `9.9.9`（已是最新版本）及解锁的「上下滑动」开关。

---

## 🛠️ 从源码构建

### 1. 编译 `pencil_input_bridge`（Android NDK r29）
```powershell
$clang = "<NDK>\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android34-clang++.cmd"
& $clang -O2 -std=c++17 -o ksu-module/bin/pencil_input_bridge native/pencil_input_bridge.cpp
```

### 2. 编译 `pencil-bond.jar`（JDK 17+ 与 D8/R8）
```powershell
javac --release 17 -encoding UTF-8 -d pencil-bond/classes_stubs (Get-ChildItem -Recurse pencil-bond/stubs -Filter *.java).FullName
javac --release 17 -encoding UTF-8 -cp pencil-bond/classes_stubs -d pencil-bond/classes_app pencil-bond/src/PencilBond.java
java -cp <r8.jar> com.android.tools.r8.D8 --release --min-api 27 --classpath pencil-bond/classes_stubs --output pencil-bond/dex_out (Get-ChildItem pencil-bond/classes_app -Filter *.class).FullName
jar cf ksu-module/pencil-bond.jar -C pencil-bond/dex_out classes.dex
```

### 3. 构建并签名 LSPosed 模块 APK（无需 Android SDK）
```powershell
cd lsposed-fwspoof
javac --release 17 -encoding UTF-8 -d classes_stubs (Get-ChildItem -Recurse stubs -Filter *.java).FullName
javac --release 17 -encoding UTF-8 -cp classes_stubs -d classes_app src/com/opd2413/pencil/fwspoof/MainHook.java
java -cp <r8.jar> com.android.tools.r8.D8 --release --min-api 27 --classpath classes_stubs --output dex_out (Get-ChildItem classes_app/com/opd2413/pencil/fwspoof -Filter *.class).FullName
python build_apk.py

keytool -genkeypair -alias opd2413 -keyalg RSA -keysize 2048 -validity 10000 -storetype PKCS12 -keystore signer/opd2413_fwspoof.p12 -storepass android -keypass android -dname "CN=OPD2413,O=Local,C=CN"
javac --release 17 -encoding UTF-8 -d signer signer/ApkV2Signer.java
java -cp signer ApkV2Signer unsigned.apk opd2413-pencil-fwspoof-v1.0.1.apk signer/opd2413_fwspoof.p12 android opd2413
```

---

## ⚠️ 安全声明

- 本项目**不修改**原机 `vendor`、`odm`、`boot`、`kernel` 分区及加密元数据，所有功能均在用户态 / DSU Overlay 中运行。
- 请勿在真小米触控笔连接时强制启用伪装测试；`MainHook.java` 已内置检测逻辑，若检测到 `MiuiBleOobHelperService` 已连接真小米笔将自动放行原生逻辑。
- 本仓库不包含任何签名私钥（`*.p12`）、设备序列号、个人蓝牙 MAC 地址或小米专有 APK 文件。
