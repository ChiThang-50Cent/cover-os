#!/usr/bin/env bash
# Runs root-watchdog.sh on a Linux host with stubbed Android tools.
# Usage: test/watchdog_test.sh [script]; WATCHDOG_SH picks the shell (default mksh, else sh).
set -u
WATCHDOG=${1:-$(dirname "$0")/../root-watchdog.sh}
SHELL_BIN=${WATCHDOG_SH:-$(command -v mksh || command -v sh)}
export PKG=dev.vmn.coverlauncher
TMP=$(mktemp -d)
BIN=$TMP/bin
export PATH="$BIN:$PATH"

is_app() { [ "$(tr '\000' '\n' 2>/dev/null < "/proc/$1/cmdline")" = "$PKG" ]; } 2>/dev/null

stop_all() {
    pkill -KILL -f "$TMP/" # daemons first, so they cannot restart an app
    for pid in $(cat "$TMP"/*/app.pids 2>/dev/null); do
        is_app "$pid" && kill -KILL "$pid"
    done
}
trap 'stop_all; rm -rf "$TMP"' EXIT
trap 'exit 1' INT TERM

mkdir "$BIN"
ln -s "$SHELL_BIN" "$BIN/sh"
ln -s "$(command -v flock)" "$BIN/flock"
ln -s "$(command -v timeout)" "$BIN/timeout"

cat > "$BIN/getprop" <<'EOF'
#!/bin/sh
echo 1
EOF

# The watchdog calls pidof exactly once per poll, which gives the test a poll clock.
cat > "$BIN/pidof" <<'EOF'
#!/bin/sh
echo poll >> "$ROOT/events"
tail -n 1 "$ROOT/app.pids" 2>/dev/null
EOF

# Like the phone, refuses a stdio descriptor that is a file under /data/adb.
cat > "$BIN/cmd" <<'EOF'
#!/usr/bin/env bash
[ "$1" = activity ] && shift
case "$1" in
    get-started-user-state) echo RUNNING_UNLOCKED ;;
    force-stop) echo force-stop >> "$ROOT/events" ;;
    start-foreground-service)
        echo start >> "$ROOT/events"
        for fd in 0 1 2; do
            case "$(readlink "/proc/$$/fd/$fd")" in
                "$ROOT"/data/adb/*) echo "$fd" >> "$ROOT/bad_fds"; refuse=1 ;;
            esac
        done
        if [ -n "${refuse:-}" ] || [ -e "$ROOT/am_fails" ]; then
            echo 'cmd: Failure calling service activity: Failed transaction (2147483646)' >&2
            exit 1
        fi
        launch-app
        echo 'Starting service: Intent { }' ;;
esac
EOF

# argv must be the package name alone, so the app is a bash reading its script from stdin.
cat > "$BIN/launch-app" <<'EOF'
#!/usr/bin/env bash
(exec -a "$PKG" bash < "$BIN/app.sh" > /dev/null 2>&1 9>&-) &
echo $! >> "$ROOT/app.pids"
EOF

# $ROOT/beat holds "<first value> <step>"; step 0 is a frozen heartbeat, "clock" is /proc/uptime.
cat > "$BIN/app.sh" <<'EOF'
read -r value step < "$ROOT/beat"
file=$ROOT/data/user/0/$PKG/files/heartbeat
while :; do
    if [ "$step" = clock ]; then
        read -r value _ < /proc/uptime
        value=${value%%.*}
    fi
    echo "$value" > "$file.new"
    mv -f "$file.new" "$file"
    [ "$step" = clock ] || value=$((value + step))
    sleep 0.1
done
EOF
chmod +x "$BIN"/{getprop,pidof,cmd,launch-app}
export BIN

# scenario <name> <beat>: a fresh fake device
scenario() {
    stop_all
    name=$1
    export ROOT=$TMP/$name
    SCRIPT=$ROOT/data/adb/service.d/cover-launcher.sh
    LOG=$ROOT/data/adb/cover-launcher/watchdog.log
    mkdir -p "$ROOT/data/adb/service.d" "$ROOT/data/user/0/$PKG/files"
    echo "$2" > "$ROOT/beat"
    : > "$ROOT/events"
    sed -e "s|/system/bin/|$BIN/|g" -e "s|/data/|$ROOT/data/|g" -e 's|^POLL=.*|POLL=0.2|' \
        "$WATCHDOG" > "$SCRIPT"
    echo "== $name"
}
daemon() { "$BIN/sh" "$SCRIPT" "$@"; }
app_pid() { tail -n 1 "$ROOT/app.pids" 2>/dev/null; }
count() { grep -c "^$1\$" "$ROOT/events"; }

failures=0
check() { # <description> <command...>
    local what=$1
    shift
    if "$@"; then echo "ok   $what"; else echo "FAIL $what"; failures=$((failures + 1)); fi
}
not() { ! "$@"; }
equal() { [ "$1" = "$2" ] || { echo "     got $1, want $2"; return 1; }; }
within() { # <min> <max> <actual>
    [ "${3:-0}" -ge "$1" ] && [ "$3" -le "$2" ] || { echo "     got $3, want $1..$2"; return 1; }
}
eventually() { # <command...>: up to 6 s
    for _ in {1..120}; do "$@" && return; sleep 0.05; done
    return 1
}
at_least() { [ "$(count "$1")" -ge "$2" ]; }
polls_pass() { eventually at_least poll $(($(count poll) + $1)); }
start_app() { launch-app; eventually is_app "$(app_pid)"; }
polls_before_start() { # <n>: polls between start n-1 (or launch) and start n
    awk -v n="$1" '/^start$/ { if (++s == n) { print p; exit } p = 0 } /^poll$/ { p++ }' "$ROOT/events"
}
status_is() { daemon --status | grep -q "^state=$1\$"; }

read -r uptime _ < /proc/uptime
uptime=${uptime%%.*}
for beat in 'a_jumping 1 100' "a_ahead_of_clock $((uptime + 100000)) 1"; do
    scenario "${beat%% *}" "${beat#* }"
    start_app
    first=$(app_pid)
    daemon
    check 'daemon polls' polls_pass 14
    check 'app was never killed' is_app "$first"
    check 'no recovery' equal "$(count force-stop) $(count start)" '0 0'
    check 'status is healthy' status_is healthy
    check 'status has missed_polls' grep -q missed_polls= "$ROOT/data/adb/cover-launcher/watchdog.status"
done

scenario b_frozen '5000 0'
start_app
first=$(app_pid)
daemon
check 'recovery happens' eventually at_least start 1
check 'recovery waits for 6 missed polls' within 6 8 "$(polls_before_start 1)"
check 'frozen app was killed' not is_app "$first"
polls_pass 4
check 'one kill and one start during grace' equal "$(count force-stop) $(count start)" '1 1'
second=$(app_pid)
check 'replacement is alive during grace' is_app "$second"
check 'still frozen after grace: retried' eventually at_least start 2
check 'retry came after 6 polls of grace' within 7 8 "$(polls_before_start 2)"

scenario c_dead '1 1'
daemon
check 'absent app is started' eventually at_least start 1
check 'on the first poll' equal "$(polls_before_start 1)" 1
check 'app runs and becomes healthy' eventually status_is healthy
polls_pass 7 # leave grace
kill -KILL "$(app_pid)" 2>/dev/null
check 'app dying later is started' eventually at_least start 2
check 'exactly once per death' equal "$(count start)" 2
check 'success is not logged as failure' not grep -Eq 'failed|Starting service' "$LOG"

scenario d_am_failure '1 1'
touch "$ROOT/am_fails"
daemon
check 'start is attempted' eventually at_least start 1
check 'am output reaches the log' eventually grep -q 'Failed transaction' "$LOG"
check 'am stdio is no file under /data/adb' not test -e "$ROOT/bad_fds"
check 'status is starting' eventually status_is starting

scenario e_daemon_restart '0 clock'
start_app
first=$(app_pid)
daemon
polls_pass 3
old_daemon=$(cat "$ROOT/data/adb/cover-launcher/watchdog.pid")
daemon --stop
check 'daemon stopped' status_is stopped
daemon
check 'new daemon polls' polls_pass 9
check 'it is a different daemon' test "$(cat "$ROOT/data/adb/cover-launcher/watchdog.pid")" != "$old_daemon"
check 'app survived' is_app "$first"
check 'no recovery' equal "$(count force-stop) $(count start)" '0 0'

echo
[ "$failures" -eq 0 ] && echo 'PASS' || { echo "$failures check(s) failed"; exit 1; }
