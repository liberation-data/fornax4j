#!/usr/bin/env bash
# Tests central-wait.sh with a stand-in for on-central.sh that logs each probe: it polls only the first missing file,
# checks the rest once, backs off, keeps to its budget, and treats "couldn't tell" as "not yet".
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT

# answers 0 for a file whose name is in $d/there, 2 for one in $d/throttled, else 1; logs each probe
cat > "$d/on-central" <<EOF
#!/bin/sh
echo "\$2" >> "$d/log"
grep -qx "\$2" "$d/throttled" 2> /dev/null && exit 2
grep -qx "\$2" "$d/there" 2> /dev/null
EOF
chmod +x "$d/on-central"
# makes a file appear after its nth probe: run in the background beside central-wait.sh
appear_after() {   # <artifact> <probes>
  for _ in $(seq 200); do
    [ "$(grep -cx "$1" "$d/log" 2> /dev/null)" -ge "$2" ] && { echo "$1" >> "$d/there"; return; }
    sleep 0.05
  done
}
files=$'org.example a 1.0\norg.example b 1.0 pom\norg.example c 1.0'
fail=0
run() {   # run <name> <expected exit> <expected text> [budget]
  local rc=0
  out=$(CENTRAL_WAIT_BUDGET="${4:-5}" CENTRAL_WAIT_FIRST=1 CENTRAL_WAIT_MAX=2 ON_CENTRAL=$d/on-central \
        "$here/central-wait.sh" <<< "$files" 2>&1) || rc=$?
  if [ "$rc" = "$2" ] && grep -q "$3" <<< "$out"; then echo "ok: $1"
  else echo "FAILED: $1 (exit $rc, wanted $2 and \"$3\")"; echo "$out"; fail=1; fi
}
reset() { : > "$d/log"; : > "$d/there"; : > "$d/throttled"; }
probes() { tr '\n' ' ' < "$d/log"; }

reset; printf 'a\nb\nc\n' > "$d/there"
run "all there" 0 "All 3 files are on Maven Central"
[ "$(probes)" = "a b c " ] || { echo "FAILED: all there, one probe each: $(probes)"; fail=1; }

# a appears after its second probe: b and c aren't asked about until then
reset; printf 'b\nc\n' > "$d/there"; appear_after a 1 &
run "the first file late" 0 "All 3 files"
wait
[ "$(probes)" = "a a b c " ] || { echo "FAILED: the first file late, polled alone: $(probes)"; fail=1; }

# c late: polling resumes at c, not from the start
reset; printf 'a\nb\n' > "$d/there"; appear_after c 1 &
run "a later file late" 0 "All 3 files"
wait
[ "$(probes)" = "a b c c " ] || { echo "FAILED: a later file late, from where it stopped: $(probes)"; fail=1; }

# the waits double, to the cap: 1 s, 2 s, 2 s, ... within a 4 s budget that is three polls (1 + 2 waited, 2 > 1 left)
reset
run "never there" 1 "a 1.0 isn't there yet, and 3 of 3 files are still to check" 4
[ "$(probes)" = "a a a " ] || { echo "FAILED: never there, backing off: $(probes)"; fail=1; }
grep -q "waiting 1 s" <<< "$out" && grep -q "waiting 2 s" <<< "$out" || { echo "FAILED: the waits: $out"; fail=1; }

# couldn't tell is not yet, and said so
reset; echo a > "$d/throttled"
run "throttled" 1 "a 1.0 couldn't be checked" 1
reset
out=$(ON_CENTRAL=$d/on-central "$here/central-wait.sh" < /dev/null 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *"no files"* ]] && echo "ok: no files" || { echo "FAILED: no files: $rc $out"; fail=1; }
exit $fail
