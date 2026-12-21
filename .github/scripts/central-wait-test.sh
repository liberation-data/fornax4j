#!/usr/bin/env bash
# Tests central-wait.sh with a stand-in for on-central.sh that logs each probe: it polls only the first missing file,
# checks the rest once, backs off, keeps to its budget, and treats "couldn't tell" as "not yet", and at the end as
# couldn't tell (exit 3), never as not there; with the Central Portal's PUBLISHED, takes a throttled file on its word.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT

# answers 0 for a file whose name is in $d/there, 2 for one in $d/throttled, else 1; logs each probe
cat > "$d/on-central" <<EOF
#!/bin/sh
echo "\$2" >> "$d/log"; echo "\$*" >> "$d/args"; echo "\${ON_CENTRAL_BUDGET:-unset}" >> "$d/budgets"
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
reset() { : > "$d/log"; : > "$d/args"; : > "$d/there"; : > "$d/throttled"; : > "$d/budgets"; }
probes() { tr '\n' ' ' < "$d/log"; }

reset; printf 'a\nb\nc\n' > "$d/there"
run "all there" 0 "All 3 files are on Maven Central"
[ "$(probes)" = "a b c " ] || { echo "FAILED: all there, one probe each: $(probes)"; fail=1; }
# each line's file type reaches the probe: b is only a POM
[ "$(tr '\n' '|' < "$d/args")" = "org.example a 1.0|org.example b 1.0 pom|org.example c 1.0|" ] \
    || { echo "FAILED: the probe's arguments: $(tr '\n' '|' < "$d/args")"; fail=1; }
# each probe may wait only what is left of the budget, and at most 5 minutes
for b in $(cat "$d/budgets"); do (( b > 0 && b <= 5 )) || { echo "FAILED: a probe's budget past what is left: $b"; fail=1; }; done
reset; printf 'a\nb\nc\n' > "$d/there"
run "all there, a long budget" 0 "All 3 files" 1000
[ "$(tr '\n' ' ' < "$d/budgets")" = "300 300 300 " ] || { echo "FAILED: a probe's budget, capped: $(tr '\n' ' ' < "$d/budgets")"; fail=1; }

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
run "throttled to the end: couldn't tell, not missing" 3 "a 1.0 couldn't be checked (repo1.maven.org kept us waiting), and 3 of 3 files are still to check: couldn't tell" 2
grep -q "not all on Maven Central" <<< "$out" && { echo "FAILED: throttled to the end, called missing: $out"; fail=1; }
# the Central Portal says published: a throttled file, and those after it, on its word; a 404 still waited out
reset; echo a > "$d/there"; echo b > "$d/throttled"
CENTRAL_PORTAL_PUBLISHED=true run "throttled, the Portal's PUBLISHED" 0 "All 3 files are on Maven Central: 1 checked on repo1.maven.org, the rest on the Central Portal's word"
[ "$(probes)" = "a b " ] || { echo "FAILED: throttled, the Portal's PUBLISHED, asked about the rest: $(probes)"; fail=1; }
reset; printf 'b\nc\n' > "$d/there"; appear_after a 1 &
CENTRAL_PORTAL_PUBLISHED=true run "a 404, the Portal's PUBLISHED: waited out" 0 "All 3 files are on Maven Central (repo1.maven.org)"
wait
[ "$(probes)" = "a a b c " ] || { echo "FAILED: a 404, the Portal's PUBLISHED: $(probes)"; fail=1; }
reset
CENTRAL_PORTAL_PUBLISHED=true run "never there, the Portal's PUBLISHED" 1 "a 1.0 isn't there yet" 2
# no budget left: no probe at all, so couldn't tell
reset; printf 'a\nb\nc\n' > "$d/there"
run "no budget" 3 "a 1.0 wasn't asked about, with no time left, and 3 of 3 files are still to check" 0
[ ! -s "$d/log" ] || { echo "FAILED: no budget, yet probed: $(probes)"; fail=1; }
reset
out=$(ON_CENTRAL=$d/on-central "$here/central-wait.sh" < /dev/null 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *"no files"* ]] && echo "ok: no files" || { echo "FAILED: no files: $rc $out"; fail=1; }
# the last line without its newline is still a file
reset; printf 'a\nb\n' > "$d/there"
out=$(ON_CENTRAL=$d/on-central "$here/central-wait.sh" < <(printf 'org.example a 1.0\norg.example b 1.0') 2>&1) && rc=0 || rc=$?
[ "$rc" = 0 ] && [[ $out == *"All 2 files"* ]] && echo "ok: no newline at the end" || { echo "FAILED: no newline at the end: $rc $out"; fail=1; }
# a jar named as one is a file too
reset; echo a > "$d/there"
out=$(ON_CENTRAL=$d/on-central "$here/central-wait.sh" <<< 'org.example a 1.0 jar' 2>&1) && rc=0 || rc=$?
[ "$rc" = 0 ] && [ "$(cat "$d/args")" = "org.example a 1.0 jar" ] && echo "ok: jar, named" || { echo "FAILED: jar, named: $rc $out"; fail=1; }
# a line that isn't <group> <artifact> <version> [jar|pom] is bad input, not a file to wait 30 minutes for
for bad in 'org.example a' 'org.example a 1.0 war' 'org.example a 1.0 pom x'; do
  reset
  out=$(ON_CENTRAL=$d/on-central "$here/central-wait.sh" <<< "$bad" 2>&1) && rc=0 || rc=$?
  [ "$rc" = 2 ] && [[ $out == *"not <group> <artifact> <version> [jar|pom]"* ]] && [ ! -s "$d/log" ] && echo "ok: bad line '$bad'" \
      || { echo "FAILED: bad line '$bad': $rc $out"; fail=1; }
done
exit $fail
