#!/bin/sh
# Fake Claude CLI for --resume: records stdin and args in the working directory, then fails.
cat > stdin.txt
printf '%s\n' "$@" > args.txt
echo "session could not be resumed" >&2
exit 1
