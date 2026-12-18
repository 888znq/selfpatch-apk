#!/usr/bin/env python3
"""Builds out/sp-krt.zip: Termux OpenJDK 17 (aarch64) + shared libs + Kotlin compiler + SpKServer."""
import os
import re
import shutil
import subprocess
import urllib.request
import zipfile

REPO = "https://packages.termux.dev/apt/termux-main/"
ARCH = "aarch64"
KOTLIN = "1.9.24"
KURL = "https://github.com/JetBrains/kotlin/releases/download/v%s/kotlin-compiler-%s.zip" % (KOTLIN, KOTLIN)
HERE = os.path.dirname(os.path.abspath(__file__))
W = os.path.abspath("krt-build")
OUT = os.path.abspath("out")
KEEP = re.compile(r"^(lib[a-z0-9+._-]*|zlib|openjdk-17)$")
PACK_VER = "1"


def fetch(url, dst):
    req = urllib.request.Request(url, headers={"User-Agent": "sp-krt"})
    with urllib.request.urlopen(req, timeout=300) as r, open(dst, "wb") as f:
        shutil.copyfileobj(r, f)


def main():
    shutil.rmtree(W, ignore_errors=True)
    os.makedirs(W)
    os.makedirs(OUT, exist_ok=True)

    idx = os.path.join(W, "Packages")
    fetch(REPO + "dists/stable/main/binary-%s/Packages" % ARCH, idx)
    pk = {}
    with open(idx, encoding="utf-8", errors="replace") as f:
        for blk in f.read().split("\n\n"):
            d = {}
            for line in blk.split("\n"):
                if ": " in line and not line.startswith(" "):
                    k, v = line.split(": ", 1)
                    d[k] = v
            if "Package" in d:
                pk[d["Package"]] = d

    need = []
    seen = set()
    stack = ["openjdk-17"]
    while stack:
        n = stack.pop()
        if n in seen:
            continue
        seen.add(n)
        if n not in pk:
            print("missing package", n)
            continue
        need.append(n)
        for dep in pk[n].get("Depends", "").split(","):
            dep = dep.strip().split("|")[0].strip()
            dep = re.sub(r"\s*\(.*\)", "", dep).strip()
            if dep and KEEP.match(dep):
                stack.append(dep)
    print("packages:", need)

    ext = os.path.join(W, "ext")
    os.makedirs(ext)
    for n in need:
        deb = os.path.join(W, n + ".deb")
        fetch(REPO + pk[n]["Filename"], deb)
        subprocess.check_call(["dpkg-deb", "-x", deb, ext])

    prefix = os.path.join(ext, "data", "data", "com.termux", "files", "usr")
    pack = os.path.join(W, "pack")
    os.makedirs(pack)
    shutil.copytree(
        os.path.join(prefix, "lib"),
        os.path.join(pack, "usr", "lib"),
        symlinks=False,
        ignore_dangling_symlinks=True,
        ignore=shutil.ignore_patterns("*.a", "pkgconfig", "cmake", "*.la"),
    )
    jdk = os.path.join(pack, "usr", "lib", "jvm", "java-17-openjdk")
    if not os.path.isfile(os.path.join(jdk, "bin", "java")):
        raise SystemExit("java launcher not found in the Termux package: " + jdk)
    for d in ("jmods", "include", "man", "demo", "sample"):
        shutil.rmtree(os.path.join(jdk, d), ignore_errors=True)

    kz = os.path.join(W, "kotlin.zip")
    fetch(KURL, kz)
    with zipfile.ZipFile(kz) as z:
        z.extractall(os.path.join(W, "kz"))
    klib = os.path.join(pack, "kotlinc", "lib")
    os.makedirs(klib)
    src_lib = os.path.join(W, "kz", "kotlinc", "lib")
    for f in os.listdir(src_lib):
        if f.endswith(".jar") and not f.endswith("-sources.jar"):
            shutil.copy2(os.path.join(src_lib, f), klib)

    cls = os.path.join(W, "serverclasses")
    os.makedirs(cls)
    subprocess.check_call(["javac", "--release", "17", "-d", cls, os.path.join(HERE, "krt", "SpKServer.java")])
    os.makedirs(os.path.join(pack, "server"))
    subprocess.check_call(["jar", "cf", os.path.join(pack, "server", "sp-kserver.jar"), "-C", cls, "."])

    with open(os.path.join(pack, "ver"), "w") as f:
        f.write(PACK_VER + "\n")

    target = os.path.join(OUT, "sp-krt.zip")
    if os.path.exists(target):
        os.remove(target)
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for root, _, files in os.walk(pack):
            for fn in files:
                full = os.path.join(root, fn)
                z.write(full, os.path.relpath(full, pack))
    print("built", target, os.path.getsize(target), "bytes")


if __name__ == "__main__":
    main()
