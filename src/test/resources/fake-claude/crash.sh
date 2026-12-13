#!/bin/sh
# Fake Claude CLI: crashes, leaking its token to stderr (the failure message must redact it).
cat > /dev/null
echo '{"type":"system","subtype":"init","session_id":"sess-crash"}'
echo "fatal: boom (token $CLAUDE_CODE_OAUTH_TOKEN)" >&2
exit 1
