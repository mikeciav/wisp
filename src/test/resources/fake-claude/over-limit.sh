#!/bin/sh
# Fake Claude CLI: reports usage over the pause threshold, then works until interrupted.
cat > /dev/null
trap 'kill $SLEEPER 2>/dev/null; exit 130' INT
echo '{"type":"system","subtype":"init","session_id":"sess-over"}'
echo '{"type":"rate_limit_event","rate_limit_info":{"status":"allowed_warning","unifiedWindows":{"five_hour":{"utilization":0.95,"resetsAt":1796884200},"seven_day":{"utilization":0.3,"resetsAt":1797127200}}}}'
# Background the sleep (off our stdout) so the INT trap runs at once instead of after the sleep.
sleep 30 >/dev/null 2>&1 &
SLEEPER=$!
wait $SLEEPER
