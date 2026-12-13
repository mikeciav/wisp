#!/bin/sh
# Fly injects every app secret as an env var too. Wisp reads tokens from files only,
# so drop the file-backed ones from the environment before the JVM (and any child) starts.
for name in $WISP_FILE_SECRETS; do
    unset "$name"
done
unset WISP_FILE_SECRETS
exec java -XX:+UseSerialGC -XX:MaxRAMPercentage=40 -jar /app/wisp.jar "$@"
