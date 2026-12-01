# Container runtime: proot or gVisor

How the container executes, how the choice is toggled, and why docker needs the
second option.

## The problem this solves

The container runs on **proot**, which is a path translator: it rewrites paths and
fakes uid 0. It does not provide a kernel. `mount(2)` returns `EPERM`, and so does
everything built on it.

That is fine for apt, git, node and a shell — and it is the only reason a container
works at all inside an unprivileged Android app. It is not fine for docker:
`dockerd` needs a mount namespace it can populate, a place to unpack image layers,
and a network stack it can decline to manage.

The usual workaround on a rooted device is to mount a FUSE overlay from an `adb`
shell. A service has no `adb` shell, which is what makes this a feature and not an
operator instruction.

## The layering

```
Android app (unprivileged, own uid, own SELinux domain)
└── proot                  filesystem view + faked uid 0
    └── runsc              user-space kernel: intercepts and implements syscalls
        └── dockerd        storage driver vfs, no iptables, no bridge
            └── containers created inside the sandbox; their volumes are mounts
                gVisor performs, not mounts the device grants
```

proot stays in the stack because `runsc` is a glibc binary: it needs the Debian tree
to load at all. proot provides the view; runsc provides the kernel; docker lives in
the kernel.

`runsc` runs with `--platform=ptrace`, which needs no `/dev/kvm` — the device cannot
open it anyway — and `--network=host`, which joins the device's network namespace
instead of building gVisor's isolated netstack.

## Prerequisites

| Requirement | Checked by | If missing |
|:--|:--|:--|
| `runsc` at `/usr/lib/vyzorix/runsc/runsc` in the rootfs | `RuntimeProbe` | `runsc is not installed in the rootfs` |
| User namespaces enabled | `/proc/sys/user/max_user_namespaces` ≠ 0 | `this kernel has user namespaces disabled` |
| The binary actually runs | `runsc --version` | `runsc is installed but did not run: …` |

`runsc` is not in the core rootfs. It is ~60 MB and most devices never use it, so it
belongs in an optional tier the way `git`/`python3`/`tmux` do. Until that tier exists,
a device only has it if the rootfs was built with it.

The probe does **not** boot a sandbox: that costs seconds and a sandbox's worth of
memory, which a status call must not spend. The three checks above separate "cannot
possibly work" from "worth trying".

## The toggle

### Configuration

`filesDir/runtime/container-runtime.json`:

```json
{ "runtime": "proot", "docker": false }
```

A file rather than SharedPreferences because everything else this app persists is a
file under `filesDir`, readable from inside the container for diagnosis. Writes are
atomic (write beside, rename over), so a crash mid-write leaves the previous choice.

Reads never throw and never guess. An unreadable, truncated, or unknown file is the
**default** (`proot`), because that is the only setting guaranteed to work everywhere.
An unknown runtime name is treated as corruption, not as a request for the default: a
server sending `gvisor` (the product's older name) must not look like it succeeded.

### API

Both are bridge APIs, reachable from the container as `wruntime` / `wruntime set`.

**`container_runtime`** — read-only. No args.

| Field | Meaning |
|:--|:--|
| `runtime` | what was asked for |
| `runtimeEffective` | what a shell would start on right now |
| `docker`, `dockerActive` | the request, and whether it will actually happen |
| `fellBack` | true when `runtimeEffective` ≠ `runtime` |
| `available`, `reason` | the probe's verdict, in a sentence an operator can act on |
| `runscVersion`, `runscPath` | what was found |
| `bundlePath`, `statePath`, `settingsPath` | where the pieces are |
| `dockerArgs` | the daemon flags, so "why no bridge" is answerable from the API |

**`container_runtime_set`** — write. Args `runtime` (`proot`/`runsc`) and/or `docker`
(`true`/`false`); at least one is required. Returns the read shape plus `changed` and
`restartRequired`.

## Failure policy

Two different rules, on purpose.

*Setting* is **fail-closed**. Enabling `runsc` on a device that cannot run it is
refused with the probe's own sentence, and nothing is written. Accepting it would
leave the shell falling back to proot while the caller believed docker was on.

*Running* is **fail-open, and reported**. If a device is already configured for `runsc`
and the binary later disappears (a rootfs reinstall), the shell opens on proot rather
than not opening at all. `fellBack` and `reason` say so, which is the difference
between a degraded device and a mysterious one.

A shell that is already open keeps the runtime it started on; the next one uses the
new setting. The API reports `restartRequired` rather than restarting behind the
caller's back.

## The docker specifics

`dockerd` is started with four refusals, each a feature the sandbox does not have:

| Flag | Why |
|:--|:--|
| `--storage-driver=vfs` | overlay2 wants a real overlayfs under `/var/lib/docker`; vfs copies whole layers. Slower and hungrier, and the only driver that works without the host cooperating. |
| `--iptables=false`, `--ip6tables=false` | docker would rewrite the host's netfilter rules. It cannot, and trying is what makes dockerd exit at startup with an opaque error. |
| `--bridge=none`, `--ip-forward=false` | no bridge to create, nothing to forward; containers use the host namespace the sandbox joined. |

Two details that are easy to get wrong and are asserted in tests:

- **`/tmp` is not mounted over** in the OCI spec. The bridge socket is bound at
  `/tmp/android.sock`; a fresh tmpfs there would hide it and every API call from
  inside the container would fail with `ENOENT`.
- **No `network` namespace** is declared, because `--network=host` joins the device's.
  Declaring one would have runsc create a second, empty stack.

The daemon is started by the same process that starts the shell
(`dockerd … & exec bash --login`), because the shell is the only process the service
starts. The trade: dockerd is not restarted if it dies. Its log is
`/var/log/dockerd.log`.

## What is verified

Unit tests (`tests/android-core/unit/...`) assert, and the gate enforces:

- the argv puts proot first, runsc second, with `--platform=ptrace`, `--network=host`,
  and the state and bundle paths;
- the bridge token rides in the sandbox environment and never in argv;
- the OCI spec does not mount `/tmp`, declares no network namespace, and roots the
  sandbox at `/`;
- the docker flags above, and that `dockerd` is backgrounded before `exec`;
- the store's corruption, unknown-name and atomic-write behaviour;
- the probe's three refusals, and that a disabled-user-namespace kernel is checked
  *before* the binary is executed;
- the API: refusals write nothing, acceptance becomes effective, and a deleted binary
  is reported as a fallback rather than as success.

## Measured on the emulator: gVisor cannot run on Android

The container tier was built for `x86_64` and its binaries were run **inside the
Android user space** of the API 33 emulator, as root, one obstacle at a time. The
point of doing it there rather than on the build host is that the build host proves
nothing about Android.

**Wall 1 — the binary runs.** Not a problem:

```
$ adb shell /data/local/tmp/runsc --version
runsc version release-20261123.2
```

**Wall 2 — the PID namespace is not required.** The spec is accepted without one:

```
$ adb shell ./runsc ... run --bundle=... t-nopid
cannot set up cgroup for root: open /dev/cpuset/t-nopid/cpuset.cpus: no such file
```

That error is progress: mount, ipc and uts namespaces were created (`CONFIG_NAMESPACES=y`,
`CONFIG_UTS_NS=y`, `CONFIG_NET_NS=y`), and the failure is Android's cgroup v1 layout.

**Wall 3 — cgroups are skippable.** `runsc` carries an `--ignore-cgroups` flag:

```
$ adb shell ./runsc ... --ignore-cgroups run --bundle=... t2
cannot create gofer process: failed to open /proc/self/uid_map:
open /proc/self/uid_map: no such file or directory
```

**Wall 4 — user namespaces, and there is no way past this one.**

```
$ adb shell 'zcat /proc/config.gz | grep USER_NS'
# CONFIG_USER_NS is not set
```

`/proc/self/uid_map` exists only when the kernel is built with user namespaces. The
gofer opens it unconditionally to decide whether it needs host RPCs, so no flag,
annotation or OCI setting replaces it. `CONFIG_USER_NS` is a compile-time decision,
which means the answer is not "gVisor has no user-space mode" — gVisor *is* user
space — but that a user-space kernel still needs the host kernel to provide
namespaces as the walls it lives inside. Android does not build those walls.

Note this is not SELinux and not `userdebug` laxness: as root the mount namespace
works (`unshare -m` exits 0), so the block is the kernel configuration itself.

What remains true: the toggle, the state machine, the fail-closed rules and the
launcher are correct and tested; and `docker run -v` inside the container remains
impossible on an unrooted Android device by any route this repository can take.

## Follow-ups

1. An optional rootfs tier carrying `runsc`, so the probe can succeed on a device
   that never had it.
2. Supervision for `dockerd` — a restart policy, or a supervisor entry, instead of a
   single backgrounded process.
3. `wruntime` reporting the sandbox state (`runsc list`) once a sandbox has been
   started at least once.
