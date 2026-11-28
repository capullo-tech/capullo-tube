# Exercises the syscall paths PRoot rewrites (exec, path lookups, pipes, fork, rename, symlinks) so
# a broken seccomp fast path shows up here rather than halfway through apk or OpenCode.
# The directory is new every run: --link2symlink keeps bookkeeping files next to hard links that
# `rm` can't stat, so a directory that ever held one can't be cleaned up here.
set -e
[ "$(echo hello | tr a-z A-Z)" = HELLO ]
[ "$(printf 'b\na\n' | sort | head -n1)" = a ]
ls -la /usr/bin >/dev/null
test -x /bin/sh
d=/tmp/tubecapullo-probe.$$
mkdir -p "$d"
echo x > "$d/f" && mv "$d/f" "$d/g" && cat "$d/g" >/dev/null
ln -s g "$d/l" && [ "$(readlink "$d/l")" = g ] && cat "$d/l" >/dev/null
readlink /proc/self/exe >/dev/null
rm -f "$d/l" "$d/g" && rmdir "$d"
( sleep 0.1; echo sub ) | grep -q sub
echo "TUBECAPULLO:probe=ok"
