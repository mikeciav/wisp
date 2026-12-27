#!/bin/sh
# Fly injects every app secret as an env var too, and [[files]] mounts default to mode 0644.
# Wisp reads tokens from 0600 files only, so tighten Fly's mounted files and drop the env vars
# before the JVM (and any child) starts.
if [ -n "${WISP_FILE_SECRETS:-}" ] && [ -d /run/secrets ]; then
    for f in /run/secrets/*; do
        [ -f "$f" ] && chmod 600 "$f"
    done
fi
for name in $WISP_FILE_SECRETS; do
    unset "$name"
done
unset WISP_FILE_SECRETS
exec java -XX:+UseSerialGC -XX:MaxRAMPercentage=40 -jar /app/wisp.jar "$@"
