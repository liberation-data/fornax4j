#!/usr/bin/env bash
# test-on-mac.sh against a stand-in ssh (#1472): the test reports copied back whole, with the tests passed or failed,
# exit with the tests' status; a copy that fails (ssh's status, or tar's on a truncated archive) exits 4 and says the
# reports are incomplete, whatever the tests' status. Nothing reaches a real host: ssh here is a script first on the PATH.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fail() { echo "FAILED: $*"; exit 1; }

# A repository of its own, as test-on-mac.sh finds its root from where it is and sends what git ls-files lists.
repo=$d/repo
mkdir -p "$repo/scripts"
cp "$here/test-on-mac.sh" "$repo/scripts/"
echo a > "$repo/a.txt"
git -C "$repo" init -q -b main
git -C "$repo" add -A
GIT_AUTHOR_NAME=t GIT_AUTHOR_EMAIL=t@example.org GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=t@example.org \
  git -C "$repo" commit -qm base

# The reports the stand-in sends: one test result, big enough that a cut-off copy ends inside it.
mkdir -p "$d/mac/fornax-core/build/test-results/test"
head -c 4000 /dev/zero | tr '\0' x > "$d/mac/fornax-core/build/test-results/test/TEST-A.xml"
(cd "$d/mac" && tar -cf "$d/reports.tar" ./fornax-core/build/test-results)
head -c 2560 "$d/reports.tar" > "$d/truncated.tar"  # the file's header and 1 KB of its 4 KB

# ssh HOST COMMAND: tells the three commands test-on-mac.sh sends apart. The source copy and the run read stdin (the
# tar, the remote script); the run exits FAKE_TESTS; the report copy writes FAKE_COPY's tar and exits FAKE_COPY_STATUS.
mkdir "$d/bin"
cat > "$d/bin/ssh" <<EOF2
#!/usr/bin/env bash
case \$2 in
  *'bash -s'*) cat > /dev/null; exit "\${FAKE_TESTS:?}" ;;
  *'tar -cf - -T -'*) cat "$d/\${FAKE_COPY:?}.tar"; exit "\${FAKE_COPY_STATUS:?}" ;;
  *'tar -xf -'*) cat > /dev/null; exit 0 ;;
  *) echo "stand-in ssh: unexpected command: \$*" >&2; exit 99 ;;
esac
EOF2
chmod +x "$d/bin/ssh"

# run TESTS COPY COPY_STATUS: test-on-mac.sh's exit status in $got, its output in $out
run() {
  got=0
  out=$(PATH="$d/bin:$PATH" FAKE_TESTS=$1 FAKE_COPY=$2 FAKE_COPY_STATUS=$3 "$repo/scripts/test-on-mac.sh" fake-mac 2>&1) || got=$?
}
report=$repo/build/mac-test/fornax-core/build/test-results/test/TEST-A.xml

# 1. the whole copy, the tests passed: 0, and the report is there
run 0 reports 0
[ "$got" = 0 ] || fail "full copy, tests passed: expected 0, got $got: $out"
cmp -s "$report" "$d/mac/fornax-core/build/test-results/test/TEST-A.xml" || fail "full copy: the report didn't arrive: $out"
[[ $out != *incomplete* ]] || fail "full copy, tests passed: said incomplete: $out"

# 2. the whole copy, a test failed: the tests' status, as before
run 1 reports 0
[ "$got" = 1 ] || fail "full copy, tests failed: expected 1, got $got: $out"
[ -f "$report" ] || fail "full copy, tests failed: the report didn't arrive: $out"
[[ $out != *incomplete* ]] || fail "full copy, tests failed: said incomplete: $out"

# 3. the connection dropped during the copy (ssh 255, the tar cut off), the tests passed: 4, and it says so
run 0 truncated 255
[ "$got" = 4 ] || fail "truncated copy, ssh 255: expected 4, got $got: $out"
[[ $out == *"reports in $repo/build/mac-test are incomplete"* ]] || fail "truncated copy, ssh 255: no message: $out"

# 4. a cut-off tar with ssh's status 0: tar's own failure counts too
run 0 truncated 0
[ "$got" = 4 ] || fail "truncated tar, ssh 0: expected 4, got $got: $out"
[[ $out == *incomplete* ]] || fail "truncated tar, ssh 0: no message: $out"

# 5. ssh failing after a whole tar, with a test failed: still 4, not the tests' 1
run 1 reports 255
[ "$got" = 4 ] || fail "full tar, ssh 255, tests failed: expected 4, got $got: $out"
[[ $out == *incomplete* ]] || fail "full tar, ssh 255, tests failed: no message: $out"

echo "test-on-mac.sh: all checks passed"
