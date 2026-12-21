#!/usr/bin/env bash
# verification-hint.sh with stand-in commands: a verification failure gets the hint, any other failure doesn't, and the
# output and exit status pass through.
set -euo pipefail
hint=$(cd "$(dirname "$0")" && pwd)/verification-hint.sh
fail() { echo "FAIL: $*"; exit 1; }

out=$("$hint" bash -c 'echo "Dependency verification failed for configuration '"':x:compileClasspath'"'"; exit 1') && fail "status 0 on a failure"
grep -q 'Dependency verification failed for configuration' <<< "$out" || fail "output not passed through: $out"
grep -q '::error title=Dependency verification::.*scripts/update-verification-metadata.sh' <<< "$out" || fail "no hint: $out"

out=$("$hint" bash -c 'echo "One artifact failed verification: x-1.0.jar"; exit 7') || status=$?
[ "${status:-0}" = 7 ] || fail "status ${status:-0}, not 7"
grep -q 'scripts/update-verification-metadata.sh' <<< "$out" || fail "no hint for a missing entry: $out"

status=0; out=$("$hint" bash -c 'echo "Compilation failed"; exit 1') || status=$?
[ "$status" = 1 ] || fail "status $status, not 1"
grep -q 'update-verification-metadata' <<< "$out" && fail "hint on a failure that isn't verification: $out"

status=0; out=$("$hint" bash -c 'echo "BUILD SUCCESSFUL"; echo "failed verification"') || status=$?
[ "$status" = 0 ] || fail "status $status on success"
grep -q 'update-verification-metadata' <<< "$out" && fail "hint on success: $out"

echo "verification-hint-test.sh: all passed"
