# One turn of an OpenCode session in /root/work, printed as one JSON event per line.
# TUBECAPULLO_SESSION continues an earlier session (opencode run -s); empty starts a new one.
mkdir -p /root/work && cd /root/work
export OPENCODE_DISABLE_AUTOUPDATE=1 OPENCODE_DISABLE_LSP_DOWNLOAD=1 OPENCODE_AUTO_SHARE=0
set -- run --format json -m "$TUBECAPULLO_MODEL" --print-logs --log-level WARN
[ -n "${TUBECAPULLO_SESSION:-}" ] && set -- "$@" -s "$TUBECAPULLO_SESSION"
# `opencode run` reads stdin when it isn't a TTY, so it must get EOF.
opencode "$@" "$(cat /root/work/.tubecapullo-prompt)" </dev/null
