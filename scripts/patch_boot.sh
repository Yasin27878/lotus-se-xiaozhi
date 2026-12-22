#!/usr/bin/env bash
set -euo pipefail

# patch_boot.sh — Zero-dependency Android boot.img ramdisk patcher for Hejia Xiaohe Lotus SE.
#
# Takes a user's own stock dumped `boot.img` (never redistributes OEM kernel binaries),
# patches ONLY the ramdisk (leaving Linux kernel and /system 100% untouched):
#   1. Enables passwordless Root USB + Wi-Fi (:5555) ADB in /prop.default.
#   2. Injects Lotus SE init.rc snippet and /sbin/lotus_*.sh scripts.
#   3. Optionally embeds the all-in-one LotusSuite.apk into ramdisk (/sbin/LotusSuite.apk)
#      so a single ~9 MB boot flash automatically bootstraps the entire speaker on first boot!
#
# Usage:
#   ./scripts/patch_boot.sh backup/boot.img work/boot_patched.img --apk dist/LotusSuite.apk
#   ./scripts/patch_boot.sh backup/boot.img work/boot_base.img --no-apk
#
# Uses embedded Python 3 stdlib internally for exact cross-platform (macOS/Linux) binary
# Android boot header & newc cpio packing without requiring mkbootimg/GNU cpio.

export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL="*"

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"

find_python3() {
  for cand in python3 python; do
    if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)' >/dev/null 2>&1; then
      echo "$cand"
      return 0
    fi
  done
  if command -v py >/dev/null 2>&1 && py -3 -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 7) else 1)' >/dev/null 2>&1; then
    echo "py -3"
    return 0
  fi
  echo "Error: Python 3.7+ is required for binary boot.img/cpio patching." >&2
  exit 1
}

PY_CMD="$(find_python3)"
# shellcheck disable=SC2086
exec $PY_CMD - "$ROOT_DIR" "$@" <<'PYEOF'
import argparse
import gzip
import hashlib
import io
import re
import stat
import struct
import sys
from pathlib import Path

BOOT_MAGIC = b"ANDROID!"
MAX_BOOT_PART_BYTES = 24 * 1024 * 1024  # 24 MiB on Lotus SE (0x1800000)

DEFAULT_PROP_PATCH = """#
# ADDITIONAL_DEFAULT_PROPERTIES (Lotus SE)
#
ro.secure=0
security.perf_harden=1
ro.adb.secure=0
ro.allow.mock.location=0
ro.debuggable=1
ro.sys.usb.charging.only=no
service.adb.tcp.port=5555
persist.adb.tcp.port=5555
persist.sys.usb.config=adb
"""


def align_up(val: int, align: int) -> int:
    return (val + align - 1) // align * align


class CpioEntry:
    def __init__(self, name: str, mode: int, data: bytes, uid=0, gid=0, nlink=1, mtime=0,
                 devmajor=0, devminor=0, rdevmajor=0, rdevminor=0):
        self.name = name
        self.mode = mode
        self.data = data
        self.uid = uid
        self.gid = gid
        self.nlink = nlink
        self.mtime = mtime
        self.devmajor = devmajor
        self.devminor = devminor
        self.rdevmajor = rdevmajor
        self.rdevminor = rdevminor


def parse_cpio_newc(raw: bytes) -> list[CpioEntry]:
    entries: list[CpioEntry] = []
    pos = 0
    total = len(raw)
    while pos + 110 <= total:
        magic = raw[pos:pos + 6]
        if magic not in (b"070701", b"070702"):
            raise ValueError(f"Unsupported cpio magic {magic!r} at offset {pos}")
        hdr = raw[pos + 6:pos + 110].decode("ascii")
        fields = [int(hdr[i * 8:(i + 1) * 8], 16) for i in range(13)]
        (_ino, mode, uid, gid, nlink, mtime, filesize,
         devmajor, devminor, rdevmajor, rdevminor, namesize, _check) = fields
        name_start = pos + 110
        name_end = name_start + namesize
        name = raw[name_start:name_end].rstrip(b"\x00").decode("utf-8", "surrogateescape")
        data_start = align_up(name_end, 4)
        data_end = data_start + filesize
        data = raw[data_start:data_end]
        pos = align_up(data_end, 4)
        if name == "TRAILER!!!":
            break
        entries.append(CpioEntry(
            name=name, mode=mode, data=data, uid=uid, gid=gid, nlink=nlink,
            mtime=mtime, devmajor=devmajor, devminor=devminor,
            rdevmajor=rdevmajor, rdevminor=rdevminor
        ))
    return entries


def build_cpio_newc(entries: list[CpioEntry]) -> bytes:
    out = bytearray()
    ino = 1
    for e in entries:
        name_bytes = e.name.encode("utf-8", "surrogateescape") + b"\x00"
        hdr = (
            f"070701"
            f"{ino:08x}"
            f"{e.mode:08x}"
            f"{e.uid:08x}"
            f"{e.gid:08x}"
            f"{e.nlink:08x}"
            f"{e.mtime:08x}"
            f"{len(e.data):08x}"
            f"{e.devmajor:08x}"
            f"{e.devminor:08x}"
            f"{e.rdevmajor:08x}"
            f"{e.rdevminor:08x}"
            f"{len(name_bytes):08x}"
            f"{0:08x}"
        ).encode("ascii")
        out.extend(hdr)
        out.extend(name_bytes)
        while len(out) % 4 != 0:
            out.append(0)
        out.extend(e.data)
        while len(out) % 4 != 0:
            out.append(0)
        ino += 1

    trailer = b"TRAILER!!!\x00"
    hdr = (
        f"070701"
        f"{0:08x}{0:08x}{0:08x}{0:08x}{1:08x}{0:08x}{0:08x}"
        f"{0:08x}{0:08x}{0:08x}{0:08x}{len(trailer):08x}{0:08x}"
    ).encode("ascii")
    out.extend(hdr)
    out.extend(trailer)
    while len(out) % 4 != 0:
        out.append(0)
    return bytes(out)


def upsert_entry(entries: list[CpioEntry], entry: CpioEntry) -> None:
    for i, e in enumerate(entries):
        if e.name == entry.name:
            entries[i] = entry
            return
    entries.append(entry)


def find_entry(entries: list[CpioEntry], name: str):
    for e in entries:
        if e.name == name:
            return e
    return None


def patch_init_rc(init_rc_bytes: bytes, snippet: str) -> bytes:
    text = init_rc_bytes.decode("utf-8", "replace").replace("\r\n", "\n")
    text = re.sub(r"\n?# === LOTUS_SE_BEGIN ===.*?# === LOTUS_SE_END ===\n?", "\n", text, flags=re.S)
    text = text.rstrip("\n") + "\n\n" + snippet.replace("\r\n", "\n").strip() + "\n"
    return text.encode("utf-8")


def patch_boot_image(input_path: Path, output_path: Path, repo_root: Path,
                     apk_path, adb_key_path) -> None:
    raw = input_path.read_bytes()
    if len(raw) < 2048 or raw[:8] != BOOT_MAGIC:
        raise ValueError(f"{input_path} is not a valid ANDROID! boot image")

    (magic, ksize, kaddr, rsize, raddr, ssize, saddr, taddr,
     psize, header_ver, os_ver) = struct.unpack("<8sIIIIIIIIII", raw[:48])
    name_bytes = raw[48:64]
    cmdline_bytes = raw[64:576]
    extra_cmdline_bytes = raw[608:1632]
    header_tail = raw[1632:psize]

    if psize not in (2048, 4096, 8192, 16384):
        raise ValueError(f"Unexpected boot page_size={psize}")

    k_off = psize
    k_padded = align_up(ksize, psize)
    r_off = k_off + k_padded
    r_padded = align_up(rsize, psize)
    s_off = r_off + r_padded
    s_padded = align_up(ssize, psize)
    extra_off = s_off + s_padded

    kernel = raw[k_off:k_off + ksize]
    ramdisk_gz = raw[r_off:r_off + rsize]
    second = raw[s_off:s_off + ssize]
    # Strip stale MTK cert1 / AVB signature footers when header_ver == 0; preserve trailing DT for v1/v2
    trailing = b""
    if header_ver > 0:
        t_raw = raw[extra_off:].rstrip(b"\x00")
        if t_raw:
            trailing = raw[extra_off:extra_off + align_up(len(t_raw), psize)]

    print(f"==> Input boot: {input_path} (kernel={ksize:,}B, ramdisk={rsize:,}B, page={psize})")

    ramdisk_cpio = gzip.decompress(ramdisk_gz)
    entries = parse_cpio_newc(ramdisk_cpio)
    print(f"    Parsed {len(entries)} ramdisk cpio entries")

    # 1. Patch default.prop -> symlink to /prop.default, and create /prop.default
    existing_prop = find_entry(entries, "prop.default")
    extra_boot_props = ""
    if existing_prop is not None:
        kept = [
            line for line in existing_prop.data.decode("utf-8", "replace").splitlines()
            if line.startswith("ro.bootimage.")
        ]
        if kept:
            extra_boot_props = "\n#\n# BOOTIMAGE_BUILD_PROPERTIES\n#\n" + "\n".join(kept) + "\n"

    prop_content = (DEFAULT_PROP_PATCH + extra_boot_props).encode("utf-8")
    upsert_entry(entries, CpioEntry("default.prop", stat.S_IFLNK | 0o777, b"/prop.default"))
    upsert_entry(entries, CpioEntry("prop.default", stat.S_IFREG | 0o600, prop_content))

    # 2. Optional personal ADB public key (NOT embedded by default!)
    if adb_key_path is not None:
        upsert_entry(entries, CpioEntry("adb_keys", stat.S_IFREG | 0o640, adb_key_path.read_bytes()))
        print(f"    Embedded optional /adb_keys from {adb_key_path}")

    # 3. Patch init.rc with boot/init.lotus.rc.snippet
    init_entry = find_entry(entries, "init.rc")
    if init_entry is None:
        raise RuntimeError("init.rc not found in boot ramdisk!")
    snippet_path = repo_root / "boot" / "init.lotus.rc.snippet"
    init_entry.data = patch_init_rc(init_entry.data, snippet_path.read_text("utf-8"))

    # 4. Inject boot/sbin/lotus_*.sh
    sbin_dir = repo_root / "boot" / "sbin"
    scripts = [
        "lotus_early.sh",
        "lotus_bt.sh",
        "lotus_bootstrap.sh",
        "lotus_xiaozhi.sh",
        "lotus_keyd.sh",
    ]
    for sc in scripts:
        sc_bytes = (sbin_dir / sc).read_text("utf-8").replace("\r\n", "\n").encode("utf-8")
        upsert_entry(entries, CpioEntry(f"sbin/{sc}", stat.S_IFREG | 0o755, sc_bytes))
    print(f"    Injected {len(scripts)} /sbin/lotus_*.sh scripts")

    # 5. Optionally embed all-in-one LotusSuite.apk into ramdisk
    if apk_path is not None:
        apk_bytes = apk_path.read_bytes()
        ver_hash = hashlib.sha256(apk_bytes).hexdigest()[:16]
        upsert_entry(entries, CpioEntry("sbin/LotusSuite.apk", stat.S_IFREG | 0o644, apk_bytes))
        upsert_entry(entries, CpioEntry("sbin/lotus_suite.ver", stat.S_IFREG | 0o644, (ver_hash + "\n").encode("ascii")))
        print(f"    Embedded /sbin/LotusSuite.apk ({len(apk_bytes):,}B, ver={ver_hash})")

    new_cpio = build_cpio_newc(entries)
    gz_buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=gz_buf, compresslevel=9, mtime=0) as gz:
        gz.write(new_cpio)
    new_ramdisk = gz_buf.getvalue()
    new_rsize = len(new_ramdisk)

    sha = hashlib.sha1()
    sha.update(kernel)
    sha.update(struct.pack("<I", ksize))
    sha.update(new_ramdisk)
    sha.update(struct.pack("<I", new_rsize))
    sha.update(second)
    sha.update(struct.pack("<I", ssize))
    if header_ver > 0:
        sha.update(struct.pack("<I", header_ver))
    boot_id = sha.digest() + b"\x00" * 12

    header = bytearray()
    header.extend(struct.pack(
        "<8sIIIIIIIIII",
        BOOT_MAGIC, ksize, kaddr, new_rsize, raddr, ssize, saddr, taddr, psize, header_ver, os_ver
    ))
    header.extend(name_bytes)
    header.extend(cmdline_bytes)
    header.extend(boot_id)
    header.extend(extra_cmdline_bytes)
    header.extend(header_tail)
    assert len(header) == psize

    out = bytearray()
    out.extend(header)
    out.extend(kernel)
    out.extend(b"\x00" * (align_up(ksize, psize) - ksize))
    out.extend(new_ramdisk)
    out.extend(b"\x00" * (align_up(new_rsize, psize) - new_rsize))
    if ssize > 0:
        out.extend(second)
        out.extend(b"\x00" * (align_up(ssize, psize) - ssize))
    if trailing:
        out.extend(trailing)

    if len(out) > MAX_BOOT_PART_BYTES:
        raise RuntimeError(
            f"Patched boot image ({len(out):,}B) exceeds 24 MiB boot partition limit!"
        )

    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_bytes(bytes(out))
    print(f"==> Patched boot written: {output_path} ({len(out) / (1024 * 1024):.2f} MiB / 24.00 MiB max)")
    print(f"    New ramdisk: {new_rsize:,}B (uncompressed {len(new_cpio):,}B)")


def main() -> int:
    repo_root = Path(sys.argv[1]).resolve()
    parser = argparse.ArgumentParser(
        prog="patch_boot.sh",
        description="Patch stock Lotus SE boot.img ramdisk (no OEM kernel redistribution)"
    )
    parser.add_argument("input_boot", type=Path, help="Path to stock dumped boot.img (e.g. backup/boot.img)")
    parser.add_argument("output_boot", type=Path, help="Output patched boot image path")
    parser.add_argument("--apk", type=Path, default=None,
                        help="Path to LotusSuite.apk to embed for zero-ADB first-boot auto-install")
    parser.add_argument("--no-apk", action="store_true",
                        help="Build minimal boot base without embedding LotusSuite.apk")
    parser.add_argument("--adb-key", type=Path, default=None,
                        help="Optional path to ~/.android/adbkey.pub (not needed since ro.adb.secure=0)")
    args = parser.parse_args(sys.argv[2:])

    apk = None
    if not args.no_apk:
        if args.apk is not None:
            apk = args.apk
        else:
            default_apk = repo_root / "dist" / "LotusSuite.apk"
            if default_apk.exists():
                apk = default_apk
        if apk is not None and not apk.exists():
            print(f"Error: APK not found: {apk}", file=sys.stderr)
            return 1

    if args.adb_key is not None and not args.adb_key.exists():
        print(f"Error: ADB key not found: {args.adb_key}", file=sys.stderr)
        return 1

    patch_boot_image(args.input_boot, args.output_boot, repo_root, apk, args.adb_key)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
PYEOF
