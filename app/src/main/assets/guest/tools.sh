# What OpenCode needs from Alpine: libstdc++ for its binary, bash for its bash tool, ripgrep for
# its grep tool (it would otherwise download a glibc build that can't run here), git for its file
# snapshots, curl for the agent. apk skips what is already installed.
set -e
apk add --no-cache bash libstdc++ ripgrep git curl
echo "--- versions ---"
bash --version | head -n1
rg --version | head -n1
git --version
echo "TUBECAPULLO:tools=ok"
