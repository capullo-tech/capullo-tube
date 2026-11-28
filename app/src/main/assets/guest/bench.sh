# Syscall-heavy micro benchmark: 200 fork/execs plus a metadata walk.
i=0
while [ "$i" -lt 200 ]; do /bin/true; i=$((i + 1)); done
find /usr/lib -maxdepth 3 >/dev/null 2>&1
echo "TUBECAPULLO:bench=ok"
