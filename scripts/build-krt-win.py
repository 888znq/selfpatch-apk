#!/usr/bin/env python3
"""Windows-friendly builder for out/sp-krt.zip (no WSL, no dpkg, no jar tool): Termux OpenJDK 17 + libs + Kotlin compiler + SpKServer."""
import glob
import gzip
import io
import lzma
import os
import re
import shutil
import subprocess
import sys
import tarfile
import urllib.request
import zipfile

REPO = "https://packages.termux.dev/apt/termux-main/"
ARCH = "aarch64"
KOTLIN = "1.9.24"
KURL = "https://github.com/JetBrains/kotlin/releases/download/v%s/kotlin-compiler-%s.zip" % (KOTLIN, KOTLIN)
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
W = "C:\\krt-build" if os.name == "nt" else os.path.join(ROOT, "krt-build")
OUT = os.path.join(ROOT, "out")
KEEP = re.compile(r"^(lib[a-z0-9+._-]*|zlib|openjdk-17)$")
PACK_VER = "1"
TPREFIX = "/data/data/com.termux/files/usr"


def fetch(url, dst):
    print("download", url, flush=True)
    req = urllib.request.Request(url, headers={"User-Agent": "sp-krt"})
    with urllib.request.urlopen(req, timeout=300) as r, open(dst, "wb") as f:
        shutil.copyfileobj(r, f)


def fetch_index(dst):
    base = REPO + "dists/stable/main/binary-%s/" % ARCH
    last = None
    for name in ("Packages", "Packages.xz", "Packages.gz"):
        try:
            tmp = dst + ".dl"
            fetch(base + name, tmp)
            raw = open(tmp, "rb").read()
            os.remove(tmp)
            if name.endswith(".xz"):
                raw = lzma.decompress(raw)
            elif name.endswith(".gz"):
                raw = gzip.decompress(raw)
            with open(dst, "wb") as f:
                f.write(raw)
            return
        except Exception as e:
            last = e
    raise SystemExit("cannot download the Termux package index: %s" % last)


def ar_members(data):
    if data[:8] != b"!<arch>\n":
        raise SystemExit("not a .deb file")
    i = 8
    while i + 60 <= len(data):
        name = data[i:i + 16].decode("ascii", "replace").strip().rstrip("/")
        size = int(data[i + 48:i + 58].decode("ascii").strip())
        yield name, data[i + 60:i + 60 + size]
        i += 60 + size
        if i % 2:
            i += 1


def norm(rel):
    if rel.startswith("./"):
        rel = rel[2:]
    return rel.lstrip("/")


def extract_deb(path, dest, links):
    with open(path, "rb") as f:
        data = f.read()
    for name, body in ar_members(data):
        if not name.startswith("data.tar"):
            continue
        if name.endswith(".xz"):
            raw = lzma.decompress(body)
        elif name.endswith(".gz"):
            raw = gzip.decompress(body)
        elif name.endswith(".zst"):
            raise SystemExit("this .deb uses zstd; run: pip install zstandard and tell the assistant")
        else:
            raw = body
        with tarfile.open(fileobj=io.BytesIO(raw)) as t:
            for m in t:
                rel = norm(m.name)
                if not rel:
                    continue
                target = os.path.join(dest, *rel.split("/"))
                if m.isdir():
                    os.makedirs(target, exist_ok=True)
                elif m.isreg():
                    os.makedirs(os.path.dirname(target), exist_ok=True)
                    src = t.extractfile(m)
                    with open(target, "wb") as o:
                        shutil.copyfileobj(src, o)
                elif m.issym():
                    links.append((target, "sym", m.linkname))
                elif m.islnk():
                    links.append((target, "hard", m.linkname))


def resolve_links(links, dest):
    pending = list(links)
    for _ in range(10):
        left = []
        for dst, kind, tgt in pending:
            if os.path.exists(dst):
                continue
            if kind == "hard":
                src = os.path.join(dest, *norm(tgt).split("/"))
            elif tgt.startswith("/"):
                if not tgt.startswith(TPREFIX):
                    continue
                src = os.path.join(dest, "data", "data", "com.termux", "files", "usr", *norm(tgt[len(TPREFIX):]).split("/"))
            else:
                src = os.path.normpath(os.path.join(os.path.dirname(dst), tgt.replace("/", os.sep)))
            if os.path.isdir(src):
                shutil.copytree(src, dst)
            elif os.path.isfile(src):
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                shutil.copy2(src, dst)
            else:
                left.append((dst, kind, tgt))
        pending = left
        if not pending:
            break


def find_tool(name):
    exe = name + (".exe" if os.name == "nt" else "")
    jh = os.environ.get("JAVA_HOME")
    if jh and os.path.isfile(os.path.join(jh, "bin", exe)):
        return os.path.join(jh, "bin", exe)
    w = shutil.which(name)
    if w:
        return w
    pats = [
        r"C:\Program Files\Android\Android Studio\jbr",
        r"C:\Program Files\Android\Android Studio\jre",
        r"C:\Program Files\Java\*",
        r"C:\Program Files\Eclipse Adoptium\*",
        r"C:\Program Files\Microsoft\jdk*",
        r"C:\Program Files\Zulu\*",
    ]
    for p in pats:
        for d in sorted(glob.glob(p), reverse=True):
            c = os.path.join(d, "bin", exe)
            if os.path.isfile(c):
                return c
    raise SystemExit("%s not found: install a JDK 17+ or set JAVA_HOME" % name)


def main():
    shutil.rmtree(W, ignore_errors=True)
    os.makedirs(W)
    os.makedirs(OUT, exist_ok=True)

    idx = os.path.join(W, "Packages")
    fetch_index(idx)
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
    print("packages:", need, flush=True)

    ext = os.path.join(W, "ext")
    os.makedirs(ext)
    links = []
    for n in need:
        deb = os.path.join(W, n.replace("+", "p") + ".deb")
        fetch(REPO + pk[n]["Filename"], deb)
        extract_deb(deb, ext, links)
        os.remove(deb)
    resolve_links(links, ext)

    prefix = os.path.join(ext, "data", "data", "com.termux", "files", "usr")
    pack = os.path.join(W, "pack")
    os.makedirs(pack)
    shutil.copytree(
        os.path.join(prefix, "lib"),
        os.path.join(pack, "usr", "lib"),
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
    subprocess.check_call([find_tool("javac"), "--release", "17", "-d", cls, os.path.join(HERE, "krt", "SpKServer.java")])
    sdir = os.path.join(pack, "server")
    os.makedirs(sdir)
    with zipfile.ZipFile(os.path.join(sdir, "sp-kserver.jar"), "w", zipfile.ZIP_DEFLATED) as jz:
        for root, _, files in os.walk(cls):
            for fn in files:
                full = os.path.join(root, fn)
                jz.write(full, os.path.relpath(full, cls).replace(os.sep, "/"))

    with open(os.path.join(pack, "ver"), "w") as f:
        f.write(PACK_VER + "\n")

    target = os.path.join(OUT, "sp-krt.zip")
    if os.path.exists(target):
        os.remove(target)
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as z:
        for root, _, files in os.walk(pack):
            for fn in files:
                full = os.path.join(root, fn)
                zi = zipfile.ZipInfo(os.path.relpath(full, pack).replace(os.sep, "/"))
                zi.compress_type = zipfile.ZIP_DEFLATED
                zi.external_attr = 0o755 << 16
                with open(full, "rb") as fh:
                    z.writestr(zi, fh.read())
    print("built", target, os.path.getsize(target), "bytes")


if __name__ == "__main__":
    main()
