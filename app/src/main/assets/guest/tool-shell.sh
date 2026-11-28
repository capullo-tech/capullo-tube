#!/bin/bash
# OpenCode runs every bash tool call as `<shell> -c <command>`, and opencode.json names this file
# as that shell. cross-spawn starts it as `<the interpreter in the line above> <this file> -c <command>`,
# so the command is the last argument.
#
# The command runs in bash, then the child lingers a second before it exits. A command that exits
# sooner can lose its output: OpenCode has not started reading the child's pipes by then and drops
# what the child wrote. Measured under PRoot on an SM-A730F with OpenCode 1.19.6: 8 parallel
# `date`/`echo` calls all returned "(no output)", the same calls followed by `sleep 1` all returned
# their text, and in a batch of 8 calls that ended in `sleep 0.25` the first 5 lost their output.
# One second costs far less than the model round trip a retry needs.
for argument; do
    command=$argument
done
status=0
/bin/bash -c "$command" || status=$?
sleep 1
exit $status
