# Reports what the guest is. The app waits for the marker on the last line.
set -e
echo "kernel : $(uname -srm)"
echo "distro : Alpine $(cat /etc/alpine-release) ($(cat /etc/apk/arch))"
echo "user   : $(id)"
echo "libc   : $(ls /lib/ld-musl-*.so.1) (musl)"
echo "arch   : $(uname -m)"
echo "TUBECAPULLO:sanity=ok"
