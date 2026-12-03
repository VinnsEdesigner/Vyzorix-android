#!/usr/bin/env bash
#
# Package an `adb` client into the on-demand `adb-<abi>.tar.gz` asset.
#
# ## Which adb, and why not Debian's
#
# The client must speak Android 13's **TLS** wireless debugging. Debian bookworm's
# `adb` is 29.0.6 (2019): it completes TCP but the transport drops with
# `already offline` because it predates the TLS/pairing protocol. Google's
# platform-tools (>= 30, 37 tested) works. So this takes an explicit binary rather
# than resolving one from a Debian suite.
#
# Google publishes platform-tools for x86_64 Linux only. An arm64 asset needs an
# arm64 build from AOSP (or a platform-tools build for that host); until then the
# arm64 tier has no working client and the asset must not be published.
#
# Usage:
#   scripts/package-adb-asset.sh --adb PATH --arch x86_64 [--out DIR]
set -euo pipefail

ADB=""
ARCH=""
OUT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/debian-container/rootfs/dist"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --adb)  ADB="$2"; shift 2 ;;
    --arch) ARCH="$2"; shift 2 ;;
    --out)  OUT="$2"; shift 2 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

[[ -n "$ADB" && -x "$ADB" ]] || { echo "--adb must be an executable adb binary" >&2; exit 2; }
case "$ARCH" in
  x86_64|arm64) ;;
  *) echo "--arch must be x86_64 or arm64" >&2; exit 2 ;;
esac

# Refuse a client that cannot do TLS wireless debugging: the failure is silent at
# connect time ("already offline"), which is not a thing to discover on a device.
version="$("$ADB" version 2>/dev/null | sed -n 's/^Version //p' | head -1)"
[[ -n "$version" ]] || { echo "$ADB did not print a version" >&2; exit 2; }
major="${version%%.*}"
[[ "$major" =~ ^[0-9]+$ ]] || major=0
if (( major < 30 )); then
  echo "adb $version is too old for TLS wireless debugging (need >= 30)" >&2
  exit 2
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/lib/vyzorix/adb/bin"
install -m 0755 "$ADB" "$work/lib/vyzorix/adb/bin/adb"
install -m 0755 "$(dirname "${BASH_SOURCE[0]}")/../debian-container/adb/adbwireless" \
  "$work/lib/vyzorix/adb/bin/adbwireless"

mkdir -p "$OUT"
asset="$OUT/adb-$ARCH.tar.gz"
tar --numeric-owner --owner=0 --group=0 --mtime=@0 --sort=name \
  -czf "$asset" -C "$work" .
echo "wrote $asset ($(stat -c %s "$asset") bytes, adb $version)"
