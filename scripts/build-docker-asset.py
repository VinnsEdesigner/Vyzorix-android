#!/usr/bin/env python3
"""Build the on-demand `docker-<abi>.tar.gz` asset.

The asset carries the engine, not the userspace: the docker CLI, podman (which
serves the Docker API), runc, conmon, the containers-common configuration, and the
shared libraries those need that the core rootfs does not ship. It extracts at the
rootfs's `/`, so the app can layer it over any core tier.

Package resolution is from the Debian bookworm indexes for the target architecture,
so the result is the same set a debootstrap of that suite would install, without
needing to execute foreign-architecture maintainer scripts.
"""
import argparse
import gzip
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

MIRROR = "http://deb.debian.org/debian"
SECURITY = "http://security.debian.org/debian-security"
SUITES = [("bookworm", MIRROR), ("bookworm-updates", MIRROR), ("bookworm-security", SECURITY)]
SEED = ["docker.io", "podman", "runc", "conmon", "containers-common", "golang-github-containers-common"]
# Provided by the core rootfs; shipping them would overwrite the base C runtime.
DENY = {
    "libc6", "libc-bin", "libgcc-s1", "libstdc++6", "base-files", "base-passwd",
    "dpkg", "debconf", "debconf-2.0", "libcrypt1", "libcrypt-dev", "libnsl2",
}
PRUNE = ["usr/share/doc", "usr/share/man", "usr/share/locale", "var/lib/dpkg", "var/lib/apt", "var/cache"]
# dockerd is not the engine here (podman serves the Docker API), and shipping it
# drags in device-mapper, gpgme and the systemd library chain for nothing.
PRUNE_FILES = [
    "usr/sbin/dockerd", "usr/sbin/docker-proxy", "usr/bin/docker-init",
    "usr/lib/docker", "usr/libexec/docker", "usr/share/docker.io", "etc/init.d/docker",
    "etc/default/docker", "etc/docker",
]


MULTIARCH = {"amd64": "x86_64-linux-gnu", "arm64": "aarch64-linux-gnu"}


def deb_arch(abi):
    return {"arm64": "arm64", "x86_64": "amd64"}[abi]


def get(url):
    with urllib.request.urlopen(url, timeout=120) as r:
        return r.read()


def load_packages(arch):
    pkgs = {}
    for suite, mirror in SUITES:
        try:
            data = gzip.decompress(get(f"{mirror}/dists/{suite}/main/binary-{arch}/Packages.gz"))
        except Exception as e:  # updates/security may be absent for an arch mirror
            print(f"warn: no index for {suite}/{arch}: {e}", file=sys.stderr)
            continue
        for block in data.decode().split("\n\n"):
            name = filename = None
            for line in block.splitlines():
                if line.startswith("Package: "):
                    name = line[9:].strip()
                elif line.startswith("Filename: "):
                    filename = line[10:].strip()
            if name and filename:
                pkgs.setdefault(name, (filename, mirror))
    return pkgs


def load_contents(arch):
    # basename -> path list, for resolving a DT_NEEDED soname to a package.
    paths = {}
    for suite, mirror in SUITES:
        try:
            raw = get(f"{mirror}/dists/{suite}/main/Contents-{arch}.gz")
            data = gzip.decompress(raw).decode(errors="replace")
        except Exception as e:
            print(f"warn: no Contents for {suite}/{arch}: {e}", file=sys.stderr)
            continue
        for line in data.splitlines():
            if not line or line[0] == " ":
                continue
            path, _, owner = line.partition(" ")
            pkg = owner.strip().split(",")[0].split("/")[-1]
            base = path.rsplit("/", 1)[-1]
            paths.setdefault(base, []).append((path, pkg))
    return paths


def fetch_deb(pkgs, name, outdir):
    filename, mirror = pkgs[name]
    target = os.path.join(outdir, os.path.basename(filename))
    if not os.path.exists(target):
        with open(target, "wb") as f:
            f.write(get(f"{mirror}/{filename}"))
    return target


def extract(deb, root):
    subprocess.run(["dpkg-deb", "-x", deb, root], check=True)


# Everything the asset might exec, including the shared libraries themselves: a
# library's own NEEDED entries are what pull in the next package (libgpgme ->
# libassuan -> libgpg-error), and scanning only the binaries missed that chain.
SCAN_DIRS = ["usr/bin", "usr/sbin", "usr/libexec", "usr/lib/podman", "usr/lib", "lib", "lib64"]


def elf_needed(root, arch):
    needed = set()
    want = {"arm64": 0xB7, "amd64": 0x3E}[arch]
    for scan in SCAN_DIRS:
        base = os.path.join(root, scan)
        for dirpath, _, files in os.walk(base):
            for f in files:
                p = os.path.join(dirpath, f)
                if os.path.islink(p) or not os.path.isfile(p):
                    continue
                with open(p, "rb") as fh:
                    if fh.read(4) != b"\x7fELF":
                        continue
                with open(p, "rb") as fh:
                    head = fh.read(20)
                import struct as _s
                if _s.unpack("<H", head[18:20])[0] != want:
                    continue  # a 32-bit or foreign helper is not this asset's business
                try:
                    out = subprocess.run(["readelf", "-d", p], capture_output=True, text=True, check=False).stdout
                except OSError:
                    continue
                for line in out.splitlines():
                    line = line.strip()
                    if "(NEEDED)" in line and "[" in line:
                        needed.add(line.split("[", 1)[1].split("]", 1)[0])
    return needed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--abi", required=True, choices=["arm64", "x86_64"])
    ap.add_argument("--out", default=".")
    args = ap.parse_args()

    arch = deb_arch(args.abi)
    work = tempfile.mkdtemp(prefix="docker-asset-")
    root = os.path.join(work, "root")
    debs = os.path.join(work, "debs")
    os.makedirs(root)
    os.makedirs(debs)
    try:
        print(f"resolving {arch} packages...")
        pkgs = load_packages(arch)
        contents = load_contents(arch)

        have = set()
        queue = list(SEED)
        while queue:
            name = queue.pop(0)
            if name in have or name in DENY or name not in pkgs:
                continue
            have.add(name)
            extract(fetch_deb(pkgs, name, debs), root)
            for rel in PRUNE_FILES:
                fp = os.path.join(root, rel)
                if os.path.isdir(fp):
                    shutil.rmtree(fp, ignore_errors=True)
                elif os.path.exists(fp):
                    os.remove(fp)
            for soname in elf_needed(root, arch):
                if os.path.exists(os.path.join(root, "usr/lib", MULTIARCH[arch], soname)):
                    continue
                candidates = [c for c in contents.get(soname, []) if MULTIARCH[arch] in c[0] or c[0].startswith(("lib/", "usr/lib/"))]
                candidates = [c for c in candidates if "i386" not in c[0] and "lib32" not in c[0] and "x32" not in c[0]]
                # Prefer the architecture's multiarch directory over /usr/lib.
                candidates.sort(key=lambda c: (MULTIARCH[arch] not in c[0], c[0]))
                for path, owner in candidates:
                    if owner not in have and owner not in DENY:
                        queue.append(owner)
                        break

        # Debian's merged-usr layout: the base rootfs has `lib -> usr/lib` (and the
        # same for lib64). `dpkg-deb -x` leaves the packages' pre-merge paths, and a
        # tar containing `./lib/` as a directory REPLACES that symlink with a real
        # directory when extracted — which breaks the dynamic loader, because the
        # loader's own symlink points into `/lib/x86_64-linux-gnu`. Merge the paths
        # under `usr/lib` and ship no top-level lib directory at all.
        for top, dest in (("lib", "usr/lib"), ("lib64", "usr/lib64")):
            src = os.path.join(root, top)
            if os.path.isdir(src) and not os.path.islink(src):
                shutil.copytree(src, os.path.join(root, dest), dirs_exist_ok=True)
                shutil.rmtree(src)

        for rel in PRUNE:
            shutil.rmtree(os.path.join(root, rel), ignore_errors=True)

        out = os.path.join(args.out, f"docker-{args.abi}.tar.gz")
        # Reproducible: fixed order, owner and mtime, no gzip timestamp.
        files = []
        for dirpath, dirs, names in os.walk(root):
            dirs.sort()
            for n in sorted(names):
                files.append(os.path.join(dirpath, n))
        env = dict(os.environ, GZIP="-9n")
        with subprocess.Popen(
            ["tar", "--numeric-owner", "--owner=0", "--group=0", "--mtime=@0",
             "--sort=name", "-czf", out, "-C", root, "."],
            env=env,
        ) as p:
            if p.wait() != 0:
                raise SystemExit("tar failed")
        print(f"packages: {' '.join(sorted(have))}")
        print(f"wrote {out} ({os.path.getsize(out)} bytes)")
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
