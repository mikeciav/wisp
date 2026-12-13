#!/bin/sh
# Fake Claude CLI: exits cleanly without writing a result file.
cat > /dev/null
echo '{"type":"system","subtype":"init","session_id":"sess-none"}'
echo '{"type":"result","is_error":false,"result":"forgot"}'
