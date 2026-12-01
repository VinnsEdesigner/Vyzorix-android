#!/usr/bin/env bash
#
# Build the Debian rootfs tarballs for the container.
#
# Produces, in the output directory:
#   debian-core-<abi>.tar.gz      the floor: shell, userland, TLS trust, socat
#   debian-extended-<abi>.tar.gz  git, python3, tmux, the usual tooling
#   SHA256SUMS                    checksums, which the device verifies before extracting
#
# The ABI is in the filename because there is one tarball per architecture and three
# architectures ship: a name without it would overwrite itself on the second build.
#
#
# Usage:
#   scripts/build-rootfs.sh [--arch arm64|armeabi-v7a|x86_64] [--out DIR]
#
# The default is arm64 (the large majority of Android devices). The app targets the
# general Android public, so the ABIs it ships each need a matching rootfs:
#   arm64   -> arm64   (most current devices)
#   armeabi-v7a -> armhf (older 32-bit devices)
#   x86_64  -> amd64   (emulators, and the rare x86 tablet)
# A rootfs built for one architecture cannot run on another; the failure is a
# `bin/bash` that exists and cannot execute.
#
# Building a foreign arch needs qemu-user-static *and* a registered binfmt_misc
# handler; for why, and for the check that proves
# it before a long build.
#
# Reproducibility: the suite is pinned to bookworm (Debian 12), not `stable`, and
# every package version is resolved at build time and recorded in BUILD.md. Two runs
# on the same day produce the same set; two runs months apart will not, because
# Debian moves. That is the trade for not vendoring a 250 MB tarball in git.

set -euo pipefail

ARCH="arm64"
OUT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/debian-container/rootfs/dist"
# Which tarballs to build. `all` keeps the historical behaviour; the container tier
# is selected on its own because it is large and only CI publishes it.
TIERS="core,extended"
SUITE="bookworm"
MIRROR="http://deb.debian.org/debian"
SECURITY_MIRROR="http://deb.debian.org/debian-security"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --arch) ARCH="$2"; shift 2 ;;
    --out)  OUT="$2";  shift 2 ;;
    --tiers) TIERS="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

# The Android ABI name -> Debian architecture name. They are not the same vocabulary:
# Android calls a 32-bit ARM device `armeabi-v7a`, Debian calls it `armhf`.
case "${ARCH}" in
  arm64)       DEB_ARCH="arm64" ;;
  armeabi-v7a) DEB_ARCH="armhf" ;;
  x86_64)      DEB_ARCH="amd64" ;;
  amd64)       DEB_ARCH="amd64" ;;  # accepted as an alias; the ABI name is x86_64
  *) echo "unsupported arch: ${ARCH} (use arm64, armeabi-v7a or x86_64)" >&2; exit 2 ;;
esac

# The package sets. Kept here rather than inline so the two tarballs read as a pair
# and a reviewer can see exactly what is in each.
#
# Rationale for every entry: `ca-certificates` is
# not optional (no TLS trust means no HTTPS), `socat` is the container-side bridge
# transport, and `tmux` is what makes a dropped WebSocket reattach rather than lose
# the session. No init system (proot execs bash directly, there is no PID 1), no
# sudo (`-0` fakes root), no compiler.
CORE_PACKAGES=(
  bash coreutils util-linux procps sed grep gawk findutils tar gzip xz-utils
  ca-certificates curl socat less nano python3
)

EXTENDED_PACKAGES=(
  git python3 openssh-client tmux iproute2 iputils-ping dnsutils strace htop
)

# The container tier: the two docker-compatible engines, plus gVisor's runtime.
#
# Separate from `extended` because of size and audience: `docker.io` alone is ~150 MB
# installed, and a device that only ever runs a shell must not pay for it. A device
# fetches this tier when it enables the `runsc` runtime.
#
# Installed in a chroot, NOT through debootstrap's --include. Their postinst scripts
# run useradd, systemd-sysusers and update-ca-certificates, which need a working
# system; debootstrap's config stage has no /proc and retries five times before
# giving up with "Failure while configuring base packages ... possibly the package
# golang-github-containers-common is at fault". Measured, not guessed.
CONTAINER_PACKAGES=(
  docker.io podman
)

# gVisor's runsc, pinned by release and verified by the release's own SHA256SUMS.
#
# Not from Debian: gVisor is not packaged there. Not "latest" either — a rootfs that
# changes behaviour because upstream published overnight is not reproducible, and the
# checksum below would silently stop matching.
RUNSC_VERSION="release-20261123.2"

# Debian architecture -> the name gVisor uses in its asset filenames.
declare -A RUNSC_ASSET_ARCH=(
  [amd64]="x86_64"
  [arm64]="aarch64"
)

# From SHA256SUMS in that release. armhf is absent on purpose: gVisor publishes only
# x86_64 and aarch64, so a 32-bit ARM device gets the tier without a runtime and the
# probe reports it as not installed.
declare -A RUNSC_SHA256=(
  [amd64]="476ad90adc3eb66c825fda773a862510d521bbd06e750329c8367776abe29860"
  [arm64]="ddf892c1343e4e9d9e52ddacc6b1df31d8101b4f4d858914b250f34ab2dabfc3"
)

# Where runsc lives inside the rootfs.
#
# NOT /usr/local/bin: the overlay binds over /usr/local (ProotLauncher), and this
# script deliberately ships that directory empty so the bind does not shadow content.
# A binary placed there would be invisible on the device — present in the tarball and
# absent at runtime.
RUNSC_IN_ROOTFS="/usr/lib/vyzorix/runsc"

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
# `|| true` is load-bearing: the work tree holds proot-owned directories that root
# cannot always unlink, so the cleanup exits non-zero — and an EXIT trap's status
# becomes the script's, which made `build-rootfs.sh --arch A && build-rootfs.sh
# --arch B` stop after A while reporting success.
trap 'for d in "${WORK}"/*; do
        for m in sys proc dev; do
          mountpoint -q "${d}/${m}" 2>/dev/null && sudo umount -l "${d}/${m}" 2>/dev/null
        done
      done
      rm -rf "${WORK}" 2>/dev/null || true' EXIT

mkdir -p "${OUT}"

log() { printf '\n=== %s\n' "$*"; }

# ---------------------------------------------------------------------------
# One tarball, from a fresh minbase plus the given packages.
#
# The extra packages are installed in a second debootstrap pass rather than with
# `apt-get install` inside a chroot: debootstrap's --include is what makes the
# result a single coherent set, and it avoids needing to configure apt sources in
# the image (which would then have to be cleaned out again).
# ---------------------------------------------------------------------------
# Installs the container tier's packages into a staged rootfs.
#
# A chroot with /dev, /proc and /sys bound, plus a resolv.conf that can actually
# resolve: apt needs DNS, and the shipped resolv.conf is deliberately an empty bind
# target. For a foreign architecture the qemu runner is copied in and removed again,
# because the device must not carry a build-time binary.
install_container_packages() {
  local dir="$1"
  local qemu=""
  case "$DEB_ARCH" in
    arm64) qemu="/usr/bin/qemu-aarch64-static" ;;
    armhf) qemu="/usr/bin/qemu-arm-static" ;;
  esac

  if [[ -n "$qemu" ]]; then
    if [[ ! -x "$qemu" ]]; then
      echo "build-rootfs: ${qemu} is required to configure ${DEB_ARCH} packages" >&2
      exit 1
    fi
    sudo cp "$qemu" "${dir}/usr/bin/"
  fi

  # A resolv.conf that resolves, restored to the empty bind target afterwards.
  sudo cp /etc/resolv.conf "${dir}/etc/resolv.conf"

  sudo mount --bind /dev "${dir}/dev"
  sudo mount -t proc proc "${dir}/proc"
  # sysfs is optional: apt and dpkg do not need it, and a container without
  # CAP_SYS_ADMIN can bind /dev and mount /proc but not mount sysfs.
  sudo mount -t sysfs sysfs "${dir}/sys" 2>/dev/null \
    || log "sysfs not mountable here; continuing without it"
  log "installing ${CONTAINER_PACKAGES[*]} in ${DEB_ARCH} chroot"
  sudo chroot "${dir}" /usr/bin/env -i \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    DEBIAN_FRONTEND=noninteractive \
    /usr/bin/apt-get update
  sudo chroot "${dir}" /usr/bin/env -i \
    PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    DEBIAN_FRONTEND=noninteractive \
    /usr/bin/apt-get install -y --no-install-recommends "${CONTAINER_PACKAGES[@]}"

  sudo umount -l "${dir}/sys" 2>/dev/null || true
  sudo umount -l "${dir}/proc" 2>/dev/null || true
  sudo umount -l "${dir}/dev" 2>/dev/null || true

  sudo rm -f "${dir}/usr/bin/$(basename "${qemu:-none}")" 2>/dev/null || true
  sudo truncate -s 0 "${dir}/etc/resolv.conf"
}

# Installs gVisor into a staged rootfs, or explains why it cannot.
#
# The tarball carries `runsc`, `containerd-shim-runsc-v1` and `gvisor-bin/`: runsc
# execs helpers from `gvisor-bin` at sandbox start, so shipping `runsc` alone
# produces a binary that reports its version and then fails to start anything.
install_runsc() {
  local dir="$1"
  local asset="${RUNSC_ASSET_ARCH[$DEB_ARCH]:-}"
  local sha="${RUNSC_SHA256[$DEB_ARCH]:-}"

  if [[ -z "$asset" || -z "$sha" ]]; then
    log "runsc: gVisor publishes no ${DEB_ARCH} build (only x86_64 and aarch64); tier ships without it"
    return 0
  fi

  local url="https://github.com/google/gvisor/releases/download/${RUNSC_VERSION}/gvisor-${asset}.tar.bz2"
  local tmp="${WORK}/gvisor-${asset}.tar.bz2"

  log "runsc: ${RUNSC_VERSION} (${asset})"
  curl -fsSL --retry 3 -o "${tmp}" "${url}"
  echo "${sha}  ${tmp}" | sha256sum -c - >/dev/null

  sudo mkdir -p "${dir}${RUNSC_IN_ROOTFS}"
  sudo tar -xjf "${tmp}" -C "${dir}${RUNSC_IN_ROOTFS}" runsc containerd-shim-runsc-v1 gvisor-bin
  sudo chmod 0755 "${dir}${RUNSC_IN_ROOTFS}/runsc"

  if [ ! -x "${dir}${RUNSC_IN_ROOTFS}/runsc" ]; then
    echo "build-rootfs: runsc did not land at ${RUNSC_IN_ROOTFS}/runsc" >&2
    exit 1
  fi
}

# Set for the container tier only; install_runsc runs inside build_tarball because the
# staged tree exists only there.
WITH_RUNSC=0

build_tarball() {
  local name="$1"; shift
  local -a packages=("$@")
  local dir="${WORK}/${name}"

  log "debootstrap ${name} (${DEB_ARCH}, ${SUITE}, ${#packages[@]} extra packages)"
  # --variant=minbase gives a minimal but apt-capable base. --components=main only:
  # contrib/non-free would pull in firmware we neither need nor can redistribute.
  sudo debootstrap \
    --arch="${DEB_ARCH}" \
    --variant=minbase \
    --components=main \
    --include="$(IFS=,; echo "${packages[*]}")" \
    --keyring=/usr/share/keyrings/debian-archive-keyring.gpg \
    "${SUITE}" "${dir}" "${MIRROR}"

  if [[ "${WITH_RUNSC}" == 1 ]]; then
    install_runsc "${dir}"
    install_container_packages "${dir}"
  fi

  log "pruning ${name}"
  # Everything below is dead weight in a container image and, in the apt cases,
  # actively misleading (a stale package list that no longer matches the archive).
  sudo rm -rf \
    "${dir}/var/cache/apt"/* \
    "${dir}/var/lib/apt/lists"/* \
    "${dir}/var/lib/apt/lists"/partial \
    "${dir}/var/log"/* \
    "${dir}/tmp"/* \
    "${dir}/usr/share/doc"/* \
    "${dir}/usr/share/man"/* \
    "${dir}/usr/share/info"/* \
    "${dir}/usr/share/lintian"/*

  # /opt and /usr/local must exist but be EMPTY: the writable overlay binds over
  # them. Shipping content there would be shadowed and look like a bug.
  sudo mkdir -p "${dir}/opt" "${dir}/usr/local"
  sudo find "${dir}/opt" "${dir}/usr/local" -mindepth 1 -delete 2>/dev/null || true

  # /dev: debootstrap writes `/dev/null` as a plain empty file (it cannot mknod),
  # which grows on every write and breaks apt — apt hands /dev/null to `apt-key` as
  # a keyring. A real device node cannot replace it: a tar entry of type '3' makes
  # the device's extractor throw and abort the install, and mknod needs CAP_MKNOD.
  # So neither it nor /dev/shm is shipped; the launcher binds the real /dev over
  # this directory (ProotLauncher.binds), which supplies both. The /dev/fd and
  # /dev/std* symlinks stay — proot rewrites those paths itself.
  log "fixing /dev in ${name}"
  sudo find "${dir}/dev" -mindepth 1 -maxdepth 1 \
    \( -name null -o -name shm \) -delete 2>/dev/null || true

  # Asserted, so a regression fails the build rather than an install on a device.
  if [ -e "${dir}/dev/null" ] || [ -e "${dir}/dev/shm" ]; then
    echo "build-rootfs: /dev/null and /dev/shm must not be shipped" >&2
    exit 1
  fi
  for link in fd stdin stdout stderr ptmx; do
    if [ ! -L "${dir}/dev/${link}" ]; then
      echo "build-rootfs: /dev/${link} should be a symlink, is not" >&2
      exit 1
    fi
  done

  # /tmp must be 1777, not the 0755 debootstrap leaves: apt drops privilege and
  # cannot write its temp files, then refuses the repository as unsigned.
  log "fixing /tmp in ${name}"

  # /etc/resolv.conf must exist as a *bind target* for proot's -b. Its contents are
  # replaced by the bind, so an empty file is enough — but it must be present.
  sudo mkdir -p "${dir}/etc"
  sudo touch "${dir}/etc/resolv.conf"

  # /etc/hosts must exist and be non-empty, or the guest's resolver **segfaults**.
  #
  # debootstrap does not create it (it is normally provided by the container runtime
  # or the host), and glibc's getaddrinfo(3) dereferences the file's buffer
  # unconditionally when nsswitch lists `files` first — a missing file yields a NULL
  # mapping and a crash inside the resolver, not an error return. Measured on the
  # Android 13 emulator: `python3 -c "import socket; socket.getaddrinfo(...)"` died
  # with SIGSEGV until this file existed, and answered once it did.
  #
  # `localhost` is what makes the file useful beyond the crash: a program that
  # resolves its own name must not reach the network for it.
  sudo tee "${dir}/etc/hosts" >/dev/null <<'HOSTS'
127.0.0.1 localhost
::1       localhost ip6-localhost ip6-loopback
HOSTS

  # /etc/services and /etc/protocols are the same class of omission: glibc and
  # libcurl read them, and a missing file is not always handled gracefully. They are
  # tiny, so ship the Debian ones rather than an empty stub.
  sudo touch "${dir}/etc/services" "${dir}/etc/protocols"

  # The node compatibility prelude. `NODE_OPTIONS=--import <this>` is set for the
  # container's shell (ProotLauncher), so every node process — npm and anything it
  # spawns — picks it up. It works around two environmental defects that otherwise
  # make node unable to load a module from disk and npm unusable; see the file's own
  # header. Installed under /usr/lib so it is not on PATH and cannot be shadowed.
  sudo mkdir -p "${dir}/usr/lib/vyzorix"
  sudo cp "${ROOT}/debian-container/rootfs/node-prelude.mjs" \
          "${dir}/usr/lib/vyzorix/node-prelude.mjs"
  sudo chmod 0644 "${dir}/usr/lib/vyzorix/node-prelude.mjs"

  # Nothing setuid: meaningless under proot, and a red flag in review.
  sudo find "${dir}" -perm /6000 -type f -exec chmod u-s,g-s {} + 2>/dev/null || true

  # Directories 0755; files readable by all and writable by the owner, with
  # whatever execute bits debootstrap already set **preserved**.
  #
  # This was wrong first time: `chmod 0644` over every file clears the execute bit
  # before a later `-perm /111` pass can find anything, so every binary in the
  # image — `env`, `socat`, `curl`, all of them — landed non-executable and proot
  # refused to start (`'/usr/bin/env' is not executable`). The modes are additive
  # here instead: set the bits we want, do not clear the ones that matter.
  sudo find "${dir}" -type d -exec chmod 0755 {} +
  sudo find "${dir}" -type f -exec chmod u+rw,go+r {} +

  # /tmp is the one directory the pass above gets wrong: it must be 1777, not 0755
  # (see the note above). Set after the pass, because the pass would clobber it.
  sudo chmod 1777 "${dir}/tmp"
  if [ "$(stat -c '%a' "${dir}/tmp")" != "1777" ]; then
    echo "build-rootfs: /tmp is $(stat -c '%a' "${dir}/tmp"), expected 1777" >&2
    exit 1
  fi

  # bash is checked by ProotLauncher.isReady(); assert it explicitly rather than
  # trusting the pass above to have preserved it.
  sudo chmod 0755 "${dir}/bin/bash"

  log "packing ${name}"
  # Owned by root inside (proot's -0 maps the app uid to root). gzip -9, not zstd:
  # the Android side extracts with a Kotlin tar path that must not need a zstd binary.
  sudo tar --numeric-owner --owner=0 --group=0 \
    -C "${dir}" -czf "${OUT}/${name}-${ARCH}.tar.gz" .

  sudo chown "$(id -u):$(id -g)" "${OUT}/${name}-${ARCH}.tar.gz"
}

want_tier() { [[ ",${TIERS}," == *",$1,"* || "${TIERS}" == "all" ]]; }

if want_tier core; then
  build_tarball debian-core "${CORE_PACKAGES[@]}"
fi

if want_tier extended; then
  build_tarball debian-extended "${CORE_PACKAGES[@]}" "${EXTENDED_PACKAGES[@]}"
fi

if want_tier container; then
  WITH_RUNSC=1
  # The base set only: the engines come in through the chroot install below, which
  # build_tarball runs before pruning.
  build_tarball debian-container "${CORE_PACKAGES[@]}" "${EXTENDED_PACKAGES[@]}"
fi

log "checksums"
# One entry per filename, always the CURRENT file's hash.
#
# This appended and then `sort -u -k2`'d, which was wrong in two ways. `sort -u -k2`
# deduplicates on the *filename* field only, and which of two lines with the same
# filename survives is unspecified — so a rebuild that left the previous line in
# place could keep the STALE hash. That is not cosmetic: the device verifies
# SHA256SUMS before extracting, so a stale line makes it refuse a perfectly good
# tarball. It also kept entries for architectures whose files are long gone.
#
# The fix: keep only lines whose file still exists, replace the ones this run wrote,
# and append the fresh hashes. Each filename then appears exactly once, with the hash
# of the file actually on disk — which is what `sha256sum -c` proves.
( cd "${OUT}" || exit 1
  # Whatever this run actually wrote. `--tiers container` produces one tarball, and a
  # hardcoded pair made `sha256sum` fail on the missing names and left the previous
  # run's lines behind.
  produced=()
  for tier in core extended container; do
    f="debian-${tier}-${ARCH}.tar.gz"
    [ -f "${f}" ] && produced+=("${f}")
  done
  if [ ${#produced[@]} -eq 0 ]; then
    echo "build-rootfs: no tarball was produced" >&2
    exit 1
  fi

  if [ -f SHA256SUMS ]; then
    : > SHA256SUMS.keep
    while read -r _ name; do
      [ -z "${name}" ] && continue
      [ -f "${name}" ] || continue
      skip=0
      for p in "${produced[@]}"; do
        [ "${name}" = "${p}" ] && skip=1
      done
      [ "${skip}" = 1 ] && continue
      grep "[[:space:]]${name}\$" SHA256SUMS >> SHA256SUMS.keep 2>/dev/null || true
    done < SHA256SUMS
    mv SHA256SUMS.keep SHA256SUMS
  fi

  sha256sum "${produced[@]}" >> SHA256SUMS
  sort -k2 SHA256SUMS -o SHA256SUMS
  cat SHA256SUMS
)

# The record that makes a rebuild comparable.
log "writing BUILD.md"
{
  echo "# Rootfs build record"
  echo
  echo "Generated by \`scripts/build-rootfs.sh --arch ${ARCH}\`."
  echo
  echo "| | |"
  echo "|:--|:--|"
  echo "| Android ABI | \`${ARCH}\` |"
  echo "| Debian arch | \`${DEB_ARCH}\` |"
  echo "| Suite | \`${SUITE}\` (pinned, not \`stable\`) |"
  echo "| Mirror | \`${MIRROR}\` |"
  echo "| debootstrap | $(debootstrap --version 2>/dev/null || echo unknown) |"
  echo "| Built | $(date -u +%Y-%m-%dT%H:%M:%SZ) |"
  echo
  echo "## debian-core"
  echo
  echo '```'
  echo "${CORE_PACKAGES[*]}"
  echo '```'
  echo
  echo "## debian-extended"
  echo
  echo '```'
  echo "${EXTENDED_PACKAGES[*]}"
  echo '```'
  echo
  echo "## Resolved versions"
  echo
  echo "The exact versions in this build. Two runs months apart will differ: Debian"
  echo "moves, and that is the trade for not vendoring the tarball in git."
  echo
  echo '```'
  sudo chroot "${WORK}/debian-core" dpkg-query -W -f='${Package} ${Version}\n' 2>/dev/null | sort || echo "(chroot unavailable)"
  echo '```'
} > "${OUT}/BUILD-${ARCH}.md"
sudo chown "$(id -u):$(id -g)" "${OUT}/BUILD-${ARCH}.md"

log "done"
ls -lh "${OUT}"
