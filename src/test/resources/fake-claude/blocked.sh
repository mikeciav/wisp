#!/bin/sh
# Fake Claude CLI: cannot finish and hands back a question.
cat > /dev/null
echo '{"type":"system","subtype":"init","session_id":"sess-blocked"}'
cat > "$WISP_RESULT" <<'JSON'
{"status":"blocked","handback":"Which config file should hold the retry flag?"}
JSON
echo '{"type":"result","is_error":false,"result":"blocked"}'
