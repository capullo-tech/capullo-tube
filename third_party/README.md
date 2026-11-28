# Vendored native sources

Copied unchanged from `~/Work/ranyue/third_party`, which took them from the pinned revisions
Mobile-Harness uses (`~/Work/Mobile-Harness/third_party`).

| Directory | Upstream | Revision | License |
|---|---|---|---|
| `proot` | https://github.com/termux/proot | `61681c6481197e3c0cec6726075053adb740f235` | GPL-2.0-or-later |
| `libandroid-shmem` | https://github.com/termux/libandroid-shmem | `7f0bd7e25dbdd146265aff7c6a890029e374622d` | BSD-3-Clause |
| `talloc` | https://www.samba.org/ftp/talloc/ (single-file copy) | 2.4.3 | LGPL-3.0-or-later |

`app/src/main/cpp/CMakeLists.txt` builds them through AGP's `externalNativeBuild` (CMake 3.22.1,
NDK 28.2) into two executables, PRoot and its loader, which the APK ships as `libproot.so` and
`libprootloader.so`. The agent runs the guest through them (`agent/LinuxEnvironment.kt`).

## Local patches

- `proot/src/tracee/seccomp.c`: when the Android app seccomp policy traps a legacy x86_64 syscall
  (SIGSYS), restart it as its modern equivalent: `readlink`→`readlinkat`, `creat`→`openat`,
  `mknod`→`mknodat`, `epoll_create`→`epoll_create1`, `inotify_init`→`inotify_init1`,
  `eventfd`→`eventfd2`, `signalfd`→`signalfd4`, `pause`→`ppoll`, `fork`/`vfork`→`clone`. Found on
  the Android 8.0 x86_64 emulator, where Ubuntu 24.04's glibc `readlink(2)` returned ENOSYS and
  broke `realpath` (apt: "flAbsPath on /var/lib/dpkg/status failed").
- `proot/src/syscall/enter.c`: bionic declares `getifaddrs(3)` and `freeifaddrs(3)` from API 24,
  and this app's minSdk is 23, so the NDK headers hide them. They are declared weakly instead: on
  Android 6 the netlink emulation answers with no interfaces (as when `getifaddrs` fails), on
  newer versions the real functions bind.
