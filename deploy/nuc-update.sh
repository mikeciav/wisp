#!/usr/bin/env bash
# Auto-updates a Compose-based Wisp checkout from origin/main without interrupting active agent runs.
set -euo pipefail

REPO_DIR="${WISP_REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
BRANCH="${WISP_UPDATE_BRANCH:-main}"
SCHEDULE_ID="${WISP_SCHEDULE_ID:-wisp-poll}"
POLL_INTERVAL="${WISP_UPDATE_POLL_INTERVAL:-15}"
DRAIN_TIMEOUT="${WISP_UPDATE_DRAIN_TIMEOUT:-5400}"
STATE_DIR="${WISP_UPDATE_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/wisp}"
LOCK_FILE="$STATE_DIR/update.lock"
STATE_FILE="$STATE_DIR/deployed-sha"

PAUSED_BY_US=0

log() {
    printf '%s [wisp-update] %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$*"
}

temporal_cli() {
    docker compose exec -T temporal temporal --address 127.0.0.1:7233 "$@"
}

cleanup() {
    if [[ "$PAUSED_BY_US" -eq 1 ]]; then
        if temporal_cli schedule toggle --schedule-id "$SCHEDULE_ID" --unpause --reason "wisp auto-update complete" >/dev/null 2>&1; then
            log "unpaused schedule $SCHEDULE_ID"
            PAUSED_BY_US=0
        else
            log "WARN: failed to unpause schedule $SCHEDULE_ID; unpause it manually in the Temporal UI"
        fi
    fi
}
trap cleanup EXIT INT TERM

parse_count() {
    python3 -c '
import json, sys
data = json.load(sys.stdin)
count = data.get("count")
if count is None:
    sys.exit(1)
print(int(count))
'
}

parse_schedule_paused() {
    python3 -c '
import json, sys
data = json.load(sys.stdin)
state = (data.get("schedule") or {}).get("state") or data.get("state") or {}
print("true" if state.get("paused") else "false")
'
}

workflow_count() {
    local query="$1"
    local raw
    raw="$(temporal_cli workflow count --query "$query" --output json)" || return 1
    printf '%s' "$raw" | parse_count
}

service_running() {
    local svc="$1"
    local cid
    cid="$(docker compose ps -q --status running "$svc")" || return 2
    [[ -n "$cid" ]]
}

agent_processes_running() {
    local wisp_rc=0
    service_running wisp || wisp_rc=$?
    if [[ "$wisp_rc" -eq 2 ]]; then
        return 2
    elif [[ "$wisp_rc" -eq 1 ]]; then
        return 1
    fi
    local rc=0
    docker compose exec -T wisp pgrep -u agent >/dev/null 2>&1 || rc=$?
    if [[ "$rc" -eq 0 ]]; then
        return 0
    elif [[ "$rc" -eq 1 ]]; then
        return 1
    else
        # Unexpected exec/pgrep failure: fail closed (treat as busy).
        return 2
    fi
}

is_idle() {
    # Query idle count before total count so a newly started active workflow cannot be misread as idle.
    local idle total
    idle="$(workflow_count 'WorkflowType="IssueWorkflow" AND ExecutionStatus="Running" AND (WispPhase="paused" OR WispPhase="in-review")')" || return 2
    total="$(workflow_count 'ExecutionStatus="Running"')" || return 2

    if (( total < idle )); then
        # Transient transition between queries; retry on next poll.
        return 1
    fi
    local active=$(( total - idle ))
    if (( active > 0 )); then
        return 1
    fi

    local agent_rc=0
    agent_processes_running || agent_rc=$?
    if [[ "$agent_rc" -eq 0 ]]; then
        return 1
    elif [[ "$agent_rc" -eq 2 ]]; then
        return 2
    fi
    return 0
}

main() {
    mkdir -p "$STATE_DIR"
    exec 9>"$LOCK_FILE"
    if ! flock -n 9; then
        log "another update is already running; skipping"
        exit 0
    fi

    cd "$REPO_DIR"

    local current_branch
    current_branch="$(git rev-parse --abbrev-ref HEAD)"
    if [[ "$current_branch" != "$BRANCH" ]]; then
        log "checkout is on '$current_branch' (expected '$BRANCH'); skipping update"
        exit 0
    fi

    if ! git diff --quiet || ! git diff --cached --quiet; then
        log "working tree has uncommitted changes; skipping update"
        exit 0
    fi

    git fetch --quiet origin "$BRANCH"

    local local_sha remote_sha deployed_sha=""
    local_sha="$(git rev-parse HEAD)"
    remote_sha="$(git rev-parse "origin/$BRANCH")"
    if [[ -f "$STATE_FILE" ]]; then
        deployed_sha="$(tr -d '[:space:]' < "$STATE_FILE")"
    fi

    if [[ "$local_sha" == "$remote_sha" ]]; then
        if [[ -z "$deployed_sha" ]]; then
            printf '%s\n' "$local_sha" > "$STATE_FILE"
            exit 0
        fi
        if [[ "$deployed_sha" == "$remote_sha" ]]; then
            exit 0
        fi
        log "retrying previous incomplete deploy of ${remote_sha:0:7}"
    else
        log "update available: ${local_sha:0:7} -> ${remote_sha:0:7}"
        git merge --ff-only --quiet "origin/$BRANCH"
    fi

    log "pre-pulling and building images while Wisp stays live"
    docker compose pull --ignore-buildable
    docker compose build

    local temporal_rc=0
    service_running temporal || temporal_rc=$?
    if [[ "$temporal_rc" -eq 2 ]]; then
        log "ERROR: could not inspect temporal service status; aborting update"
        exit 1
    fi

    if [[ "$temporal_rc" -eq 0 ]]; then
        local desc_json
        if desc_json="$(temporal_cli schedule describe --schedule-id "$SCHEDULE_ID" --output json 2>/dev/null)"; then
            local already_paused
            already_paused="$(printf '%s' "$desc_json" | parse_schedule_paused)"
            if [[ "$already_paused" != "true" ]]; then
                temporal_cli schedule toggle --schedule-id "$SCHEDULE_ID" --pause --reason "wisp auto-update" >/dev/null
                PAUSED_BY_US=1
                log "paused schedule $SCHEDULE_ID while draining"
            else
                log "schedule $SCHEDULE_ID is already paused; will leave it paused"
            fi
        else
            log "schedule $SCHEDULE_ID not found; skipping pause"
        fi

        local deadline=$(( $(date +%s) + DRAIN_TIMEOUT ))
        while true; do
            local idle_rc=0
            is_idle || idle_rc=$?
            if [[ "$idle_rc" -eq 0 ]]; then
                break
            elif [[ "$idle_rc" -eq 2 ]]; then
                log "ERROR: could not verify idle state; aborting update without restarting Wisp"
                exit 1
            fi
            if (( $(date +%s) >= deadline )); then
                log "ERROR: drain timed out after ${DRAIN_TIMEOUT}s; aborting update without restarting Wisp"
                exit 1
            fi
            log "active work in flight; waiting ${POLL_INTERVAL}s"
            sleep "$POLL_INTERVAL"
        done
    else
        log "temporal service is not running; checking for active agent processes"
        local agent_rc=0
        agent_processes_running || agent_rc=$?
        if [[ "$agent_rc" -ne 1 ]]; then
            log "ERROR: active agent processes or unable to verify wisp container; aborting update"
            exit 1
        fi
    fi

    log "applying update ${remote_sha:0:7}"
    docker compose up -d
    printf '%s\n' "$remote_sha" > "$STATE_FILE"
    log "deployed ${remote_sha:0:7}"
}

{ main "$@"; exit; }
