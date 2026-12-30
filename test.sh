#!/usr/bin/env bash
# Runs the desktop tests; needs a JDK only. Never touches build/, which holds the signing key.
set -euo pipefail
cd "$(dirname "$0")"

OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT

# No android.jar: Snapshot must stay free of android.*.
javac --release 17 -Xlint:all -d "$OUT" src/dev/vmn/coverlauncher/Snapshot.java test/ParserTest.java
java -cp "$OUT" dev.vmn.coverlauncher.ParserTest test/fixtures

bash test/watchdog_test.sh
