import argparse
import hashlib
import os
from pathlib import Path
import shutil
import tempfile
import urllib.request

NAME = "target-sysroot-ohos-26.0.1.130-1"
BASE_URL = "https://d.linhandevci.online:10449/kotlin/native"
CHECKSUMS = {
    "tar.gz": "164370d5aab61b1489c0bbe0282b90e7a44ffb7af4b7f103316d7535de2247f5",
    "zip": "69742ca5324b76accbaf0e06c9ec602d0eed46d74f921422bac1ef4318111d31",
}


def complete(directory):
    files = ["usr/include/stdio.h", "usr/include/c++/v1/vector"]
    for triple in ("aarch64-linux-ohos", "x86_64-linux-ohos"):
        files.extend([
            f"usr/lib/{triple}/Scrt1.o",
            f"usr/lib/{triple}/libc++_shared.so",
            f"lib/{triple}/libclang_rt.builtins.a",
        ])
    return all((directory / path).is_file() for path in files)


def install(root, archive):
    cache = root / "cache"
    cache.mkdir(parents=True, exist_ok=True)
    destination = root / NAME
    marker = root / ".extracted"
    with (cache / ".lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.lockf(lock, fcntl.LOCK_EX, 0, 0)

        installed = marker.read_text(encoding="utf-8").splitlines() if marker.exists() else []
        if NAME in installed and complete(destination):
            print(f"Already installed {destination}")
            return

        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            stage = Path(tmp)
            ext = "zip" if os.name == "nt" else "tar.gz"
            package = stage / f"{NAME}.{ext}"
            if archive:
                shutil.copyfile(archive, package)
            else:
                url = f"{BASE_URL}/{package.name}"
                print(f"Downloading {url}", flush=True)
                with urllib.request.urlopen(url, timeout=60) as response, package.open("wb") as output:
                    shutil.copyfileobj(response, output)
            if hashlib.sha256(package.read_bytes()).hexdigest() != CHECKSUMS[ext]:
                raise ValueError(f"SHA-256 mismatch for {package.name}")

            shutil.unpack_archive(package, stage)
            if not complete(stage / NAME):
                raise ValueError(f"Incomplete sysroot in {package.name}")

            entries = dict.fromkeys(installed + [NAME])
            updated = stage / ".extracted"
            updated.write_bytes("".join(f"{name}\n" for name in entries).encode("utf-8"))
            backup = stage / "previous"
            if destination.exists():
                destination.rename(backup)
            try:
                (stage / NAME).rename(destination)
                updated.replace(marker)
            except OSError:
                if destination.exists():
                    destination.rename(stage / NAME)
                if backup.exists():
                    backup.rename(destination)
                raise
        print(f"Installed {destination}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Install the shared Kotlin/Native OHOS sysroot.")
    parser.add_argument("--archive", type=Path, help="Use a local archive instead of downloading it.")
    parser.add_argument("--konan-data-dir", type=Path, default=os.getenv("KONAN_DATA_DIR", Path.home() / ".konan"))
    options = parser.parse_args()
    install(options.konan_data_dir.expanduser() / "dependencies", options.archive)
