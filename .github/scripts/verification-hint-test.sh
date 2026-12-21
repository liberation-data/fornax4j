#!/usr/bin/env bash
# verification-hint.sh with stand-in commands: a verification failure gets the hint, any other failure doesn't, and the
# output and exit status pass through; and --log, on a log already written, says the same and nothing else.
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

# Gradle's other wordings, and the --log form release-deps.sh uses
log=$(mktemp); trap 'rm -f "$log"' EXIT
for line in "3 artifacts failed verification:" "  These files failed verification:" \
    "Dependency verification failed for configuration ':x:runtimeClasspath'"; do
  echo "$line" > "$log"
  out=$("$hint" --log "$log") || fail "--log missed: $line"
  grep -q '^::error title=Dependency verification::.*scripts/update-verification-metadata.sh' <<< "$out" \
    || fail "--log hint for '$line': $out"
done
echo "Could not GET 'https://repo.example/a.pom'. Received status code 429" > "$log"
status=0; out=$("$hint" --log "$log") || status=$?
[ "$status" = 1 ] && [ -z "$out" ] || fail "--log on a failure that isn't verification: status $status, '$out'"
"$hint" --log > /dev/null 2>&1 && fail "--log without a file"

echo "verification-hint-test.sh: all passed"
