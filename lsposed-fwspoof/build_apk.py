import os
import struct
import zipfile
import io

BASE = os.path.dirname(os.path.abspath(__file__))
PKG_NAME = 'com.opd2413.pencil.fwspoof'
VERSION_CODE = 2
VERSION_NAME = '1.0.1'
MIN_SDK = 27
TARGET_SDK = 34
APP_LABEL = 'OPD2413 触控笔固件伪装'
XPOSED_DESC = '伪装小米焦点触控笔 Pro 固件版本为 9.9.9，解锁上下滑动开关并拦截误推送 OTA'
XPOSED_MIN_VER = 82
SCOPE_PKG = 'com.xiaomi.bluetooth'
SCOPE_RES_ID = 0x7F010000
ENTRY_CLASS = 'com.opd2413.pencil.fwspoof.MainHook'

# Android resource types
TYPE_REFERENCE = 0x01
TYPE_STRING = 0x03
TYPE_INT_DEC = 0x10
TYPE_INT_BOOLEAN = 0x12

ANDROID_NS = 'http://schemas.android.com/apk/res/android'


def build_string_pool(strings, utf8=False):
    flags = (1 << 8) if utf8 else 0
    offsets = []
    blob = bytearray()
    for s in strings:
        offsets.append(len(blob))
        if utf8:
            u16len = len(s.encode('utf-16-le')) // 2
            enc = s.encode('utf-8')
            blen = len(enc)
            if u16len >= 0x80:
                blob.append(0x80 | ((u16len >> 8) & 0x7F))
                blob.append(u16len & 0xFF)
            else:
                blob.append(u16len)
            if blen >= 0x80:
                blob.append(0x80 | ((blen >> 8) & 0x7F))
                blob.append(blen & 0xFF)
            else:
                blob.append(blen)
            blob.extend(enc)
            blob.append(0)
        else:
            u16 = s.encode('utf-16-le')
            u16len = len(u16) // 2
            if u16len >= 0x8000:
                blob.extend(struct.pack('<HH', 0x8000 | ((u16len >> 16) & 0x7FFF), u16len & 0xFFFF))
            else:
                blob.extend(struct.pack('<H', u16len))
            blob.extend(u16)
            blob.extend(b'\x00\x00')
    while len(blob) % 4 != 0:
        blob.append(0)
    header_size = 28
    strings_start = header_size + 4 * len(strings)
    total_size = strings_start + len(blob)
    header = struct.pack(
        '<HHIIIIII',
        0x0001,       # RES_STRING_POOL_TYPE
        header_size,
        total_size,
        len(strings),
        0,            # styleCount
        flags,
        strings_start,
        0,            # stylesStart
    )
    offset_table = struct.pack(f'<{len(offsets)}I', *offsets) if offsets else b''
    return header + offset_table + bytes(blob)


def build_axml():
    # Strings mapped to android.R.attr resource IDs MUST come first (indices 0..N-1)
    attr_res_map = [
        ('label', 0x01010001),
        ('name', 0x01010003),
        ('hasCode', 0x0101000C),
        ('value', 0x01010024),
        ('resource', 0x01010025),
        ('minSdkVersion', 0x0101020C),
        ('versionCode', 0x0101021B),
        ('versionName', 0x0101021C),
        ('targetSdkVersion', 0x01010270),
    ]
    strings = [name for name, _ in attr_res_map]
    str_idx = {s: i for i, s in enumerate(strings)}

    def intern(s):
        if s not in str_idx:
            str_idx[s] = len(strings)
            strings.append(s)
        return str_idx[s]

    # Pre-intern all strings
    for s in [
        'android', ANDROID_NS,
        'manifest', 'package', PKG_NAME, VERSION_NAME,
        'uses-sdk',
        'application', APP_LABEL,
        'meta-data',
        'xposedmodule',
        'xposeddescription', XPOSED_DESC,
        'xposedminversion',
        'xposedscope',
    ]:
        intern(s)

    def make_attr(ns, name, raw_val, data_type, data):
        ns_i = intern(ns) if ns is not None else 0xFFFFFFFF
        name_i = intern(name)
        raw_i = intern(raw_val) if raw_val is not None else 0xFFFFFFFF
        return struct.pack('<IIIHBBI', ns_i, name_i, raw_i, 8, 0, data_type, data & 0xFFFFFFFF)

    def start_ns(line, prefix, uri):
        return struct.pack('<HHIIIII', 0x0100, 16, 24, line, 0xFFFFFFFF, intern(prefix), intern(uri))

    def end_ns(line, prefix, uri):
        return struct.pack('<HHIIIII', 0x0101, 16, 24, line, 0xFFFFFFFF, intern(prefix), intern(uri))

    def start_el(line, name, attrs):
        ext = struct.pack(
            '<IIHHHHHH',
            0xFFFFFFFF,     # ns
            intern(name),   # name
            20,             # attributeStart
            20,             # attributeSize
            len(attrs),     # attributeCount
            0,              # idIndex
            0,              # classIndex
            0               # styleIndex
        )
        body = ext + b''.join(attrs)
        header = struct.pack('<HHIII', 0x0102, 16, 16 + len(body), line, 0xFFFFFFFF)
        return header + body

    def end_el(line, name):
        return struct.pack('<HHIIIII', 0x0103, 16, 24, line, 0xFFFFFFFF, 0xFFFFFFFF, intern(name))

    # Build XML nodes (android:* attributes sorted by resId ascending, then non-ns attrs)
    nodes = bytearray()
    nodes.extend(start_ns(1, 'android', ANDROID_NS))

    # <manifest android:versionCode="1" android:versionName="1.0.0" package="...">
    nodes.extend(start_el(2, 'manifest', [
        make_attr(ANDROID_NS, 'versionCode', None, TYPE_INT_DEC, VERSION_CODE),
        make_attr(ANDROID_NS, 'versionName', VERSION_NAME, TYPE_STRING, intern(VERSION_NAME)),
        make_attr(None, 'package', PKG_NAME, TYPE_STRING, intern(PKG_NAME)),
    ]))

    # <uses-sdk android:minSdkVersion="27" android:targetSdkVersion="34" />
    nodes.extend(start_el(3, 'uses-sdk', [
        make_attr(ANDROID_NS, 'minSdkVersion', None, TYPE_INT_DEC, MIN_SDK),
        make_attr(ANDROID_NS, 'targetSdkVersion', None, TYPE_INT_DEC, TARGET_SDK),
    ]))
    nodes.extend(end_el(3, 'uses-sdk'))

    # <application android:label="..." android:hasCode="true">
    nodes.extend(start_el(4, 'application', [
        make_attr(ANDROID_NS, 'label', APP_LABEL, TYPE_STRING, intern(APP_LABEL)),
        make_attr(ANDROID_NS, 'hasCode', None, TYPE_INT_BOOLEAN, 0xFFFFFFFF),
    ]))

    # <meta-data android:name="xposedmodule" android:value="true" />
    nodes.extend(start_el(5, 'meta-data', [
        make_attr(ANDROID_NS, 'name', 'xposedmodule', TYPE_STRING, intern('xposedmodule')),
        make_attr(ANDROID_NS, 'value', None, TYPE_INT_BOOLEAN, 0xFFFFFFFF),
    ]))
    nodes.extend(end_el(5, 'meta-data'))

    # <meta-data android:name="xposeddescription" android:value="..." />
    nodes.extend(start_el(6, 'meta-data', [
        make_attr(ANDROID_NS, 'name', 'xposeddescription', TYPE_STRING, intern('xposeddescription')),
        make_attr(ANDROID_NS, 'value', XPOSED_DESC, TYPE_STRING, intern(XPOSED_DESC)),
    ]))
    nodes.extend(end_el(6, 'meta-data'))

    # <meta-data android:name="xposedminversion" android:value="82" />
    nodes.extend(start_el(7, 'meta-data', [
        make_attr(ANDROID_NS, 'name', 'xposedminversion', TYPE_STRING, intern('xposedminversion')),
        make_attr(ANDROID_NS, 'value', None, TYPE_INT_DEC, XPOSED_MIN_VER),
    ]))
    nodes.extend(end_el(7, 'meta-data'))

    # <meta-data android:name="xposedscope" android:resource="@array/xposed_scope" />
    nodes.extend(start_el(8, 'meta-data', [
        make_attr(ANDROID_NS, 'name', 'xposedscope', TYPE_STRING, intern('xposedscope')),
        make_attr(ANDROID_NS, 'resource', None, TYPE_REFERENCE, SCOPE_RES_ID),
    ]))
    nodes.extend(end_el(8, 'meta-data'))

    nodes.extend(end_el(4, 'application'))
    nodes.extend(end_el(2, 'manifest'))
    nodes.extend(end_ns(1, 'android', ANDROID_NS))

    # Build chunks: string pool + res map + nodes
    sp = build_string_pool(strings, utf8=False)
    res_ids = [rid for _, rid in attr_res_map]
    res_map = struct.pack('<HHI', 0x0180, 8, 8 + 4 * len(res_ids)) + struct.pack(f'<{len(res_ids)}I', *res_ids)

    payload = sp + res_map + bytes(nodes)
    header = struct.pack('<HHI', 0x0003, 8, 8 + len(payload))
    return header + payload


def build_resources_arsc():
    global_pool = build_string_pool([SCOPE_PKG], utf8=False)
    type_pool = build_string_pool(['array'], utf8=False)
    key_pool = build_string_pool(['xposed_scope'], utf8=False)

    # ResTable_typeSpec (0x0202) for type id=1 (array), 1 entry
    type_spec = struct.pack(
        '<HHIBBHI',
        0x0202,   # RES_TABLE_TYPE_SPEC_TYPE
        16,       # headerSize
        20,       # totalSize (16 + 4)
        1,        # id (1 = array)
        0,        # res0
        0,        # res1
        1,        # entryCount
    ) + struct.pack('<I', 0)

    # ResTable_type (0x0201) for type id=1 (array), default config (64 bytes)
    config = struct.pack('<I', 64) + b'\x00' * 60
    entry_offsets = struct.pack('<I', 0)
    # ResTable_map_entry (16 bytes) + 1 ResTable_map (12 bytes)
    map_entry = struct.pack(
        '<HHIII',
        16,       # size
        0x0001,   # FLAG_COMPLEX
        0,        # key index -> "xposed_scope"
        0,        # parent
        1,        # count
    )
    # AOSP array bag item #0 uses 0x01000001 (verified against SecurityCore.apk)
    map_item = struct.pack(
        '<IHBBI',
        0x01000001,  # name
        8,           # Res_value.size
        0,           # res0
        TYPE_STRING, # dataType
        0,           # string index 0 -> "com.xiaomi.bluetooth"
    )
    type_header_size = 20 + len(config)  # 84
    entries_start = type_header_size + len(entry_offsets)  # 88
    type_body = entry_offsets + map_entry + map_item
    type_chunk = struct.pack(
        '<HHIBBHII',
        0x0201,                 # RES_TABLE_TYPE_TYPE
        type_header_size,
        type_header_size + len(type_body),
        1,                      # id (1 = array)
        0,                      # flags
        0,                      # reserved
        1,                      # entryCount
        entries_start,
    ) + config + type_body

    # ResTable_package (0x0200)
    pkg_header_size = 288
    type_strings_off = pkg_header_size
    key_strings_off = type_strings_off + len(type_pool)
    pkg_body = type_pool + key_pool + type_spec + type_chunk
    pkg_name_u16 = PKG_NAME.encode('utf-16-le').ljust(256, b'\x00')
    assert len(pkg_name_u16) == 256
    pkg_header = struct.pack(
        '<HHII256sIIIII',
        0x0200,
        pkg_header_size,
        pkg_header_size + len(pkg_body),
        0x7F,
        pkg_name_u16,
        type_strings_off,
        1,               # lastPublicType (1-based? Wait: aapt2 uses 0 or count; non-zero safe)
        key_strings_off,
        1,               # lastPublicKey
        0,               # typeIdOffset
    )
    assert len(pkg_header) == pkg_header_size
    pkg_chunk = pkg_header + pkg_body

    table_body = global_pool + pkg_chunk
    table_header = struct.pack('<HHII', 0x0002, 12, 12 + len(table_body), 1)
    return table_header + table_body


def build_unsigned_apk():
    manifest = build_axml()
    arsc = build_resources_arsc()
    dex = open(os.path.join(BASE, 'dex_out', 'classes.dex'), 'rb').read()
    xposed_init = (ENTRY_CLASS + '\n').encode('utf-8')

    # Save debug copies too
    with open(os.path.join(BASE, 'AndroidManifest.xml'), 'wb') as f:
        f.write(manifest)
    with open(os.path.join(BASE, 'resources.arsc'), 'wb') as f:
        f.write(arsc)

    out_apk = os.path.join(BASE, 'unsigned.apk')
    with zipfile.ZipFile(out_apk, 'w') as zf:
        # 1. resources.arsc FIRST, ZIP_STORED, 4-byte aligned data offset
        name = 'resources.arsc'
        zi = zipfile.ZipInfo(name, date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_STORED
        zi.create_system = 3
        zi.external_attr = 0o644 << 16
        # Calculate data offset: local hdr (30) + len(name)
        data_off = zf.fp.tell() + 30 + len(name.encode('utf-8'))
        pad = (4 - (data_off % 4)) % 4
        if pad:
            zi.extra = b'\x00' * pad
        zf.writestr(zi, arsc)

        # 2. AndroidManifest.xml (ZIP_DEFLATED)
        zi = zipfile.ZipInfo('AndroidManifest.xml', date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.create_system = 3
        zi.external_attr = 0o644 << 16
        zf.writestr(zi, manifest)

        # 3. classes.dex (ZIP_DEFLATED)
        zi = zipfile.ZipInfo('classes.dex', date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.create_system = 3
        zi.external_attr = 0o644 << 16
        zf.writestr(zi, dex)

        # 4. assets/xposed_init (ZIP_DEFLATED)
        zi = zipfile.ZipInfo('assets/xposed_init', date_time=(2026, 1, 1, 0, 0, 0))
        zi.compress_type = zipfile.ZIP_DEFLATED
        zi.create_system = 3
        zi.external_attr = 0o644 << 16
        zf.writestr(zi, xposed_init)

    # Verify ZIP_STORED + 4-byte alignment of resources.arsc
    raw = open(out_apk, 'rb').read()
    sig, ver, flags, method, mtime, mdate, crc, csize, usize, fnlen, exlen = struct.unpack_from('<IHHHHHIIIHH', raw, 0)
    assert sig == 0x04034B50
    fname = raw[30:30 + fnlen].decode('utf-8')
    arsc_data_off = 30 + fnlen + exlen
    assert fname == 'resources.arsc', fname
    assert method == 0, method
    assert arsc_data_off % 4 == 0, f'unaligned resources.arsc offset: {arsc_data_off}'
    print(f'Built {out_apk} ({len(raw)} bytes)')
    print(f'  AndroidManifest.xml: {len(manifest)} bytes')
    print(f'  resources.arsc:      {len(arsc)} bytes (STORED, data_off={arsc_data_off}, aligned={arsc_data_off % 4 == 0})')
    print(f'  classes.dex:         {len(dex)} bytes')
    print(f'  assets/xposed_init:  {xposed_init.decode().strip()!r}')


if __name__ == '__main__':
    build_unsigned_apk()
