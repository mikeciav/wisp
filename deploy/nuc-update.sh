#!/usr/bin/env bash
# Auto-updates a Compose-based Wisp checkout from origin/<branch> (branch mode) or the latest
# stable vX.Y.Z release tag (release mode) without interrupting active agent runs.
set -euo pipefail

REPO_DIR="${WISP_REPO:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
MODE="${WISP_UPDATE_MODE:-branch}"
BRANCH="${WISP_UPDATE_BRANCH:-main}"
SCHEDULE_ID="${WISP_SCHEDULE_ID:-wisp-poll}"
POLL_INTERVAL="${WISP_UPDATE_POLL_INTERVAL:-15}"
DRAIN_TIMEOUT="${WISP_UPDATE_DRAIN_TIMEOUT:-5400}"
UNPAUSE_ATTEMPTS="${WISP_UPDATE_UNPAUSE_ATTEMPTS:-12}"
UNPAUSE_RETRY_DELAY="${WISP_UPDATE_UNPAUSE_RETRY_DELAY:-5}"
STATE_DIR="${WISP_UPDATE_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/wisp}"
LOCK_FILE="$STATE_DIR/update.lock"
STATE_FILE="$STATE_DIR/deployed-sha"

PAUSED_BY_US=0
TEMP_ERR=""
SLEEP_PID=""

log() {
    printf '%s [wisp-update] %s\n' "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" "$*"
}

temporal_cli() {
    docker compose exec -T temporal temporal "$@" --address 127.0.0.1:7233
}

cleanup() {
    set +e
    if [[ -n "$SLEEP_PID" ]]; then
        kill "$SLEEP_PID" 2>/dev/null || true
        SLEEP_PID=""
    fi
    if [[ -n "$TEMP_ERR" ]]; then
        rm -f "$TEMP_ERR"
    fi
    if [[ "$PAUSED_BY_US" -eq 1 ]]; then
        local attempt
        for (( attempt = 1; attempt <= UNPAUSE_ATTEMPTS; attempt++ )); do
            if temporal_cli schedule toggle --schedule-id "$SCHEDULE_ID" --unpause --reason "wisp auto-update complete" >/dev/null 2>&1; then
                log "unpaused schedule $SCHEDULE_ID"
                PAUSED_BY_US=0
                return
            fi
            if (( attempt < UNPAUSE_ATTEMPTS )); then
                sleep "$UNPAUSE_RETRY_DELAY"
            fi
        done
        log "WARN: failed to unpause schedule $SCHEDULE_ID after $UNPAUSE_ATTEMPTS attempts; unpause it manually in the Temporal UI"
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

parse_count() {
    python3 -c '
import json, sys
data = json.load(sys.stdin)
if not isinstance(data, dict):
    sys.exit(1)
if "count" not in data:
    print(0)
else:
    count = data["count"]
    if count is None or isinstance(count, bool):
        sys.exit(1)
    print(int(count))
'
}

parse_schedule_paused() {
    python3 -c '
import json, sys
data = json.load(sys.stdin)
if not isinstance(data, dict):
    sys.exit(1)
state = (data.get("schedule") or {}).get("state") or data.get("state") or {}
print("true" if state.get("paused") else "false")
'
}

latest_release_tag() {
    python3 -c '
import re, sys
pat = re.compile(r"^refs/tags/(v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*))$")
best = None
for line in sys.stdin:
    parts = line.strip().split()
    if len(parts) < 2:
        continue
    m = pat.match(parts[1])
    if not m:
        continue
    key = (int(m.group(2)), int(m.group(3)), int(m.group(4)))
    if best is None or key > best[0]:
        best = (key, m.group(1))
if best is not None:
    print(best[1])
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
    if [[ "$MODE" != "branch" && "$MODE" != "release" ]]; then
        log "ERROR: unsupported WISP_UPDATE_MODE '$MODE' (expected 'branch' or 'release')"
        exit 1
    fi

    mkdir -p "$STATE_DIR"
    exec 9>"$LOCK_FILE"
    if ! flock -n 9; then
        log "another update is already running; skipping"
        exit 0
    fi

    cd "$REPO_DIR"

    local current_branch
    current_branch="$(git rev-parse --abbrev-ref HEAD)"
    if [[ "$MODE" == "branch" ]]; then
        if [[ "$current_branch" != "$BRANCH" ]]; then
            log "checkout is on '$current_branch' (expected '$BRANCH'); skipping update"
            exit 0
        fi
    else
        if [[ "$current_branch" != "$BRANCH" && "$current_branch" != "HEAD" ]]; then
            log "checkout is on '$current_branch' (expected '$BRANCH' or detached HEAD); skipping update"
            exit 0
        fi
    fi

    if ! git diff --quiet || ! git diff --cached --quiet; then
        log "working tree has uncommitted changes; skipping update"
        exit 0
    fi

    local local_sha target_sha target_tag="" target_label deployed_sha=""
    local_sha="$(git rev-parse HEAD)"
    if [[ "$MODE" == "branch" ]]; then
        git fetch --quiet origin "$BRANCH"
        target_sha="$(git rev-parse "origin/$BRANCH")"
        target_label="${target_sha:0:7}"
    else
        local ls_out
        ls_out="$(git ls-remote --tags --refs origin 'refs/tags/v*')"
        target_tag="$(printf '%s\n' "$ls_out" | latest_release_tag)"
        if [[ -z "$target_tag" ]]; then
            log "no stable release tags (vX.Y.Z) found on origin; skipping update"
            exit 0
        fi
        git fetch --quiet --force origin "refs/tags/$target_tag:refs/tags/$target_tag"
        target_sha="$(git rev-parse "refs/tags/${target_tag}^{commit}")"
        target_label="${target_tag} (${target_sha:0:7})"
    fi

    if [[ -f "$STATE_FILE" ]]; then
        deployed_sha="$(tr -d '[:space:]' < "$STATE_FILE")"
    fi

    if [[ "$local_sha" == "$target_sha" ]]; then
        if [[ -z "$deployed_sha" ]]; then
            printf '%s\n' "$local_sha" > "$STATE_FILE"
            exit 0
        fi
        if [[ "$deployed_sha" == "$target_sha" ]]; then
            exit 0
        fi
        log "retrying previous incomplete deploy of $target_label"
    else
        # Record pre-update SHA if unset so a failed build or drain still retries on the next run.
        if [[ -z "$deployed_sha" ]]; then
            printf '%s\n' "$local_sha" > "$STATE_FILE"
            deployed_sha="$local_sha"
        fi
        log "update available: ${local_sha:0:7} -> $target_label"
        if [[ "$MODE" == "branch" ]]; then
            git merge --ff-only --quiet "origin/$BRANCH"
        else
            git checkout --quiet --detach "refs/tags/$target_tag"
        fi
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
        local desc_json="" desc_rc=0
        TEMP_ERR="$(mktemp)"
        desc_json="$(temporal_cli schedule describe --schedule-id "$SCHEDULE_ID" --output json 2>"$TEMP_ERR")" || desc_rc=$?
        if [[ "$desc_rc" -eq 0 ]]; then
            local already_paused
            already_paused="$(printf '%s' "$desc_json" | parse_schedule_paused)"
            if [[ "$already_paused" != "true" ]]; then
                temporal_cli schedule toggle --schedule-id "$SCHEDULE_ID" --pause --reason "wisp auto-update" >/dev/null
                PAUSED_BY_US=1
                log "paused schedule $SCHEDULE_ID while draining"
            else
                log "schedule $SCHEDULE_ID is already paused; will leave it paused"
            fi
        elif grep -qiE 'not[[:space:]]*found|NotFound' "$TEMP_ERR"; then
            log "schedule $SCHEDULE_ID not found; skipping pause"
        else
            local err_msg
            err_msg="$(tr '\n' ' ' < "$TEMP_ERR")"
            log "ERROR: could not inspect schedule $SCHEDULE_ID ($err_msg); aborting update"
            exit 1
        fi
        rm -f "$TEMP_ERR"
        TEMP_ERR=""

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
            sleep "$POLL_INTERVAL" &
            SLEEP_PID=$!
            wait "$SLEEP_PID"
            SLEEP_PID=""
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

    log "applying update $target_label"
    docker compose up -d
    printf '%s\n' "$target_sha" > "$STATE_FILE"
    log "deployed $target_label"
}

{ main "$@"; exit; }
