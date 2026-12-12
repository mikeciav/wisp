#!/bin/sh
# Fake Claude CLI: finishes the task. Records stdin, args and env in the working directory for the tests.
cat > stdin.txt
printf '%s\n' "$@" > args.txt
env > env.txt
echo '{"type":"system","subtype":"init","session_id":"sess-done"}'
echo '{"type":"assistant","message":{"content":[{"type":"text","text":"working"}]}}'
echo '{"type":"rate_limit_event","rate_limit_info":{"status":"allowed","unifiedWindows":{"five_hour":{"utilization":0.2,"resetsAt":1796884200},"seven_day":{"utilization":0.1,"resetsAt":1797127200}}}}'
cat > "$WISP_RESULT" <<'JSON'
{"status":"done","summary":"Added the retry flag","prTitle":"Add retry flag","commitMessage":"feat: add retry flag"}
JSON
echo '{"type":"result","is_error":false,"result":"ok"}'
