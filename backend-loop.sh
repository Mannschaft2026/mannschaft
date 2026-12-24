#!/bin/bash
# Spring Boot auto-restart loop (WSL native filesystem)
# Installed to /home/kenta/backend-loop.sh by /陣立て
# Stop: place .stop-backend file in C:\Claude\mannschaft\, or use /撤収

export HOME=/home/kenta
STOP_FLAG="/mnt/c/Claude/mannschaft/.stop-backend"
LOG="/mnt/c/Claude/mannschaft/logs/backend-loop.log"
BACKEND="/home/kenta/mannschaft/backend"

ts() { date '+%Y/%m/%d %H:%M:%S'; }

stop_requested() {
    if [ -f "$STOP_FLAG" ]; then
        rm -f "$STOP_FLAG"
        echo "[$(ts)] stop flag detected. halting." >> "$LOG"
        return 0
    fi
    return 1
}

sync_main() {
    local stage=directory branch target
    if ! cd "$BACKEND" 2>/dev/null; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    stage=fetch
    if ! GIT_TERMINAL_PROMPT=0 git fetch --quiet origin refs/heads/main:refs/remotes/origin/main >/dev/null 2>&1; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    stage=branch
    branch=$(git symbolic-ref --quiet --short HEAD 2>/dev/null) || branch=
    if [ "$branch" != main ]; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    stage=target
    target=$(git rev-parse --verify 'refs/remotes/origin/main^{commit}' 2>/dev/null) || target=
    if [ -z "$target" ]; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    stage=tracked-changes
    if ! git -c core.fileMode=false diff --quiet --no-ext-diff HEAD -- :/ 2>/dev/null; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    stage=fast-forward
    if ! git merge --no-autostash --ff-only --quiet "$target" >/dev/null 2>&1; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    stage=head
    HEAD_SHA=$(git rev-parse --verify 'HEAD^{commit}' 2>/dev/null) || HEAD_SHA=
    if [ "$HEAD_SHA" != "$target" ]; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
    # gradlew の実行ビット差を許容し、追跡ファイルの内容を確認する。
    stage=tracked-changes
    if ! git -c core.fileMode=false diff --quiet --no-ext-diff HEAD -- :/ 2>/dev/null; then
        echo "[$(ts)] sync failed: $stage" >> "$LOG"
        return 1
    fi
}

mkdir -p /mnt/c/Claude/mannschaft/logs

while true; do
    stop_requested && break

    if ! sync_main; then
        stop_requested && break
        echo "[$(ts)] retrying in 5 seconds..." >> "$LOG"
        sleep 5
        continue
    fi
    stop_requested && break

    echo "[$(ts)] starting Spring Boot (WSL) HEAD=$HEAD_SHA" >> "$LOG"
    bash ./gradlew bootRun --no-daemon >> /home/kenta/bootRun.log 2>&1
    echo "[$(ts)] Spring Boot exited (code: $?)." >> "$LOG"

    stop_requested && break
    echo "[$(ts)] restarting in 5 seconds..." >> "$LOG"
    sleep 5
done
