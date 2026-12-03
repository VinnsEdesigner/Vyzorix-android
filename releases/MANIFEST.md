# Container asset manifest

SHA-256 of every published asset. The authoritative copy is the `SHA256SUMS` release
asset; this is a readable record in git.

Release: `runtime-assets-20261203` (`latest`), which carries the rootfs tarballs and
the on-demand runtime assets in one place — the app fetches everything from
`releases/latest/download/`, so they must live in the same release.

## Runtime assets (fetched when the runtime is switched on)

```
06a9b6529f1e8cfd33d83493544d54cda74160bf3e1c829b1ba54e215f974b1c  runsc-arm64.tar.gz
58913e0cd9431e9123f0d5b5d31636212ca1005d9bb8fb4bbe4ec706c156b85f  docker-arm64.tar.gz
5a0aefaf8ee9976df46f6ccafeb622d8e559ea6867eeb2c79f8d4d657e8498b1  adb-x86_64.tar.gz
425ca85cb0de5b39add289631feba6eefe622fbc62f2eb298a14f08348d0e88b  adb-arm64.tar.gz
c716e961ff50217bae7d6203240dd6b8b7ac09efb5de838d507106212c0b28f4  runsc-x86_64.tar.gz
a14564d3cbb76327b6a769a20e28d99e3845d49a0a9d6cdfede786fb347a1b84  docker-x86_64.tar.gz
```

Sizes:

```
runsc-arm64.tar.gz    14549809
docker-arm64.tar.gz   43759484
runsc-x86_64.tar.gz   16227227
docker-x86_64.tar.gz  47796232
adb-x86_64.tar.gz     4544269
adb-arm64.tar.gz      9505403
```

## Rootfs tiers (carried in the same release)

```
fb49d61c24f9ef06c9fcd012833b17c272eb8aa699700b2d1ff704ddd3dee2b2  debian-core-arm64.tar.gz
c8176e3f13ec0a893335a0cff73be50068392f1ebe16ce951c2aff89b31848fd  debian-core-x86_64.tar.gz
f53a3084f021ca6e63e74fe0ab0eea484f1c253f19babcabbb3cf760070b84c3  debian-extended-arm64.tar.gz
85f5b8b85b0a329f24523f6a33528cf6b53c097de9486143235d9d5de116f89f  debian-extended-x86_64.tar.gz
```
