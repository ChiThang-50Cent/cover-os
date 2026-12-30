#!/system/bin/sh
# Independent Magisk service.d watchdog. The app rewrites its heartbeat every 5 s awake.
# Health is counted in polls, never clock time: neither sleep nor the app advances in suspend.
set -u
SCRIPT=/data/adb/service.d/cover-launcher.sh
STATE=/data/adb/cover-launcher
PKG=dev.vmn.coverlauncher
HEARTBEAT=/data/user/0/$PKG/files/heartbeat
POLL=5
# Polls without a new heartbeat before recovery, and polls of grace after one (30 s awake).
MISSED_LIMIT=6

watchdog_pid() {
    pid=
    [ -r "$STATE/watchdog.pid" ] && read -r pid < "$STATE/watchdog.pid"
    case "$pid" in ''|*[!0-9]*) return 1 ;; esac
    [ -r "/proc/$pid/cmdline" ] || return 1
    command_line=$(tr '\000' ' ' < "/proc/$pid/cmdline")
    case "$command_line" in *"$SCRIPT --daemon"*) return 0 ;; *) return 1 ;; esac
}

case "${1:-}" in
    --stop)
        if watchdog_pid; then
            kill -TERM "$pid"
            for attempt in 1 2 3 4 5; do
                kill -0 "$pid" 2>/dev/null || break
                sleep 1
            done
            watchdog_pid && kill -KILL "$pid" 2>/dev/null
        fi
        exit 0 ;;
    --status)
        if watchdog_pid; then cat "$STATE/watchdog.status"; else echo state=stopped; fi
        exit 0 ;;
    --daemon) ;;
    '')
        nohup /system/bin/sh "$SCRIPT" --daemon </dev/null >/dev/null 2>&1 &
        exit 0 ;;
    *) echo "Usage: $SCRIPT [--status|--stop]" >&2; exit 2 ;;
esac

mkdir -p "$STATE"
chmod 700 "$STATE"
exec 9>"$STATE/watchdog.lock"
# mksh keeps extra descriptors private unless explicitly passed to the child.
/system/bin/flock -n 9 9>&9 || exit 0
printf '%s\n' "$$" > "$STATE/watchdog.pid"
trap 'rm -f "$STATE/watchdog.pid"; exit 0' TERM INT HUP

log() {
    if [ -f "$STATE/watchdog.log" ] && [ "$(stat -c %s "$STATE/watchdog.log")" -gt 102400 ]; then
        mv -f "$STATE/watchdog.log" "$STATE/watchdog.log.previous"
    fi
    printf '%s %s\n' "$(date '+%Y-%m-%d %H:%M:%S')" "$*" >> "$STATE/watchdog.log"
}

status() {
    printf 'watchdog_pid=%s\nstate=%s\n%s\n' "$$" "$1" "$2" > "$STATE/watchdog.status.tmp"
    mv -f "$STATE/watchdog.status.tmp" "$STATE/watchdog.status"
}

app_pids() {
    pids=
    for candidate in $(pidof "$PKG" 2>/dev/null); do
        [ -r "/proc/$candidate/cmdline" ] || continue
        name=$(tr '\000' '\n' < "/proc/$candidate/cmdline")
        [ "$name" = "$PKG" ] && pids="$pids $candidate"
    done
}

status waiting_for_unlock 'reason=boot_or_credential_storage'
while [ "$(getprop sys.boot_completed)" != 1 ] ||
        [ "$(/system/bin/timeout 5 cmd activity get-started-user-state 0 2>/dev/null)" != RUNNING_UNLOCKED ]; do
    sleep "$POLL" 9>&- &
    wait $! || true
done
log 'Boot and credential storage ready'
# A restarted daemon has missed nothing yet, so a running app gets the full window.
last_hb=
missed=0
polls_since_start=$MISSED_LIMIT
while true; do
    polls_since_start=$((polls_since_start + 1))
    app_pids
    hb=
    [ -r "$HEARTBEAT" ] && read -r hb < "$HEARTBEAT"
    # Compared as text: the value may jump after suspend and exceed 32-bit arithmetic.
    if [ -n "$hb" ] && [ "$hb" != "$last_hb" ]; then
        last_hb=$hb
        missed=0
    else
        missed=$((missed + 1))
    fi
    grace=
    [ "$polls_since_start" -le "$MISSED_LIMIT" ] && grace=1
    if [ -n "$grace" ] && { [ -z "$pids" ] || [ -z "$last_hb" ]; }; then
        status starting "app_pids=$pids missed_polls=$missed"
    elif [ -n "$pids" ] && [ "$missed" -lt "$MISSED_LIMIT" ]; then
        status healthy "app_pids=$pids missed_polls=$missed"
    else
        log "Recovering: app_pids=$pids missed_polls=$missed"
        status recovering "app_pids=$pids missed_polls=$missed"
        # SIGKILL works even for SIGSTOP or an unresponsive main/worker thread.
        for candidate in $pids; do kill -KILL "$candidate" 2>/dev/null || true; done
        /system/bin/timeout 5 cmd activity force-stop --user 0 "$PKG" >/dev/null 2>&1 || true
        rm -f "$HEARTBEAT"
        # Not `am`: it is a wrapper whose `cmd` child would outlive timeout and hold this pipe open.
        # system_server may not receive a /data/adb file descriptor; the call fails if it is stdio.
        output=$(/system/bin/timeout 10 cmd activity start-foreground-service --user 0 -n "$PKG/.CoverService" 2>&1) ||
            log "Foreground service start failed ($?), retrying after grace: $output"
        last_hb=
        missed=0
        polls_since_start=0
    fi
    # Do not let an orphaned sleep retain the singleton lock during replacement.
    sleep "$POLL" 9>&- &
    wait $! || true
done
