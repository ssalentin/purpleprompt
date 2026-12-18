#!/usr/bin/env python3
"""Assemble the public Linux kit only from a portable signed Android release and a clean service build."""
from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
APK = "Purple-Prompt.apk"
KIT = "Purple-Prompt-linux.tar.gz"
SERVER = ROOT / "server"
QR = Path("node_modules/qrcode-terminal")


def require(ok, message):
    if not ok:
        raise SystemExit(message)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def read(path):
    require(path.is_file() and not path.is_symlink(), f"Missing or unsafe input: {path}")
    return path.read_bytes()


def checksum(files):
    return "".join(f"{sha(data)}  {name}\n" for name, data in sorted(files.items())).encode()


def apk_entries(path):
    # v1 signing metadata may be present or absent. All payload entries must be identical.
    with zipfile.ZipFile(path) as archive:
        require(len(set(archive.namelist())) == len(archive.infolist()), "Duplicate Android ZIP entries")
        return {f.filename: sha(archive.read(f)) for f in archive.infolist()
                if not re.fullmatch(r"META-INF/(?:MANIFEST\.MF|[^/]+\.(?:RSA|EC|DSA|SF))", f.filename)}


def verify_android(android, signed, version):
    build = android / "app/build"
    config = read(build / "generated/source/buildConfig/release/dev/t3talk/BuildConfig.java").decode()
    for setting in ['DEFAULT_SERVER = "";', 'TEST_TONE = false;', 'DEBUG = false;',
                    'APPLICATION_ID = "dev.t3talk";', f'VERSION_NAME = "{version}";']:
        require(setting in config, "Expected a matching portable release with an empty -PtalkServer and no probe.")
    unsigned = build / "outputs/apk/release/app-release-unsigned.apk"
    require(apk_entries(unsigned) == apk_entries(signed), "Signed APK differs from the verified portable build.")
    subprocess.run([sys.executable, str(ROOT / "scripts/verify-apk.py"), "--release", str(signed)], check=True)
    with zipfile.ZipFile(signed) as archive:
        require(archive.read("assets/notices/Purple-Prompt-MIT.txt") == read(ROOT / "LICENSE"), "APK license mismatch")
        for notice in (ROOT / "android/app/src/main/assets/notices").iterdir():
            require(archive.read("assets/notices/" + notice.name) == read(notice), "Missing attribution in APK")


def build_service(work):
    # No local .env, old build products, keys, caches or untracked JS enter the kit.
    work.mkdir()
    for name in ("package.json", "package-lock.json", "tsconfig.json"):
        shutil.copyfile(SERVER / name, work / name)
    for folder in ("src", "test"):
        (work / folder).mkdir()
        for source in (SERVER / folder).glob("*.ts"):
            (work / folder / source.name).write_bytes(read(source))
    for command in (["npm", "ci", "--include=dev", "--ignore-scripts", "--no-audit", "--no-fund"],
                    ["npm", "run", "build"]):
        subprocess.run(command, cwd=work, check=True)
    files = {"server/package.json": read(work / "package.json")}
    for js in (work / "dist/src").glob("*.js"):
        files["server/dist/src/" + js.name] = read(js)
    for needed in ("index", "config", "admin", "devices", "pair-page", "mcp"):
        require("server/dist/src/" + needed + ".js" in files, "Incomplete compiled service")
    qr = work / QR
    for src in [qr / "LICENSE", qr / "package.json", qr / "lib/main.js", *sorted((qr / "vendor/QRCode").glob("*.js"))]:
        files["server/" + src.relative_to(work).as_posix()] = read(src)
    return files


def make_tar(files):
    buffer = io.BytesIO()
    with gzip.GzipFile(fileobj=buffer, mode="wb", mtime=0, compresslevel=6) as gz:
        with tarfile.open(fileobj=gz, mode="w|", format=tarfile.USTAR_FORMAT) as tar:
            for name, data in sorted(files.items()):
                entry = tarfile.TarInfo("Purple-Prompt/" + name)
                entry.mode = 0o755 if name == "install.sh" else 0o644
                entry.size = len(data)
                tar.addfile(entry, io.BytesIO(data))
    return buffer.getvalue()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--android", type=Path, default=ROOT / "android", help="Portable Android build directory")
    parser.add_argument("--apk", type=Path, required=True, help="Signed APK from that same portable build")
    parser.add_argument("--out", type=Path, default=ROOT / "dist/public")
    args = parser.parse_args()
    version = json.loads(read(SERVER / "package.json"))["version"]
    verify_android(args.android.resolve(), args.apk.resolve(), version)
    require(args.apk.resolve() != (args.out / APK).resolve(), "Supply the APK from a separate signing directory.")
    args.out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.out) as temp:
        staging = Path(temp)
        files = build_service(staging / "server")
        for name in ("LICENSE", "install.sh", "deploy/setup.mjs", "deploy/t3talk.service", "deploy/Caddyfile.example",
                     "deploy/QR-NOTICES.txt", "server/.env.example"):
            files[name] = read(ROOT / name)
        files["START.md"] = read(ROOT / "deploy/START.md")
        files["VERSION"] = (version + "\n").encode()
        files[APK] = read(args.apk)
        files["RELEASE-SHA256SUMS"] = checksum(files)
        output = {APK: files[APK], KIT: make_tar(files)}
        output["SHA256SUMS"] = checksum(output)
        for name, data in output.items():
            (staging / name).write_bytes(data)
        subprocess.run(["sha256sum", "--check", "SHA256SUMS"], cwd=staging, check=True)
        for name in output:
            (staging / name).replace(args.out / name)
    print(f"Purple Prompt {version} · portable Linux kit and Android APK in {args.out}")


if __name__ == "__main__":
    main()
