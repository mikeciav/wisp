#!/bin/sh
# Fake Claude CLI for --resume: records stdin and args in the working directory, prints a JSON result.
cat > stdin.txt
printf '%s\n' "$@" > args.txt
echo '{"type":"result","subtype":"success","is_error":false,"result":"Added the retry flag; tests remain."}'
