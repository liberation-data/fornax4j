#!/usr/bin/env bash
# Tests on-central.sh against a local server: a repository that throttles and then has the jar (with Retry-After and
# without), one that throttles to the end, one that asks for longer than the probe waits (or for more than bash's
# arithmetic holds, or with a leading zero), and one that plainly hasn't it. Waits are shortened through ON_CENTRAL_MAX_WAIT and ON_CENTRAL_BUDGET.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'kill "${server:-}" 2>/dev/null || true; rm -rf "$d"' EXIT

cat > "$d/server.py" <<'PY'
import http.server, sys
hits = {}
class H(http.server.BaseHTTPRequestHandler):
    def answer(self, body):
        kind = self.path.split('/')[1]
        hits[kind] = hits.get(kind, 0) + 1
        if kind == 'later':      # throttled twice, then there
            code = 429 if hits[kind] <= 2 else 200
        elif kind == 'long':     # throttled past five tries, then there: only a time budget, not a count, finds it
            code = 429 if hits[kind] <= 6 else 200
        elif kind == 'plain':    # throttled twice without Retry-After, then there: the probe's own backoff
            code = 429 if hits[kind] <= 2 else 200
        elif kind in ('busy', 'still', 'slow', 'octal', 'huge'):   # throttled every time (still: without Retry-After)
            code = 429
        elif kind == 'gone':     # plainly not there
            code = 404
        elif kind == 'pomonly':  # an artifact that is only a POM: the POM there, no jar
            code = 200 if self.path == '/pomonly/org/example/thing/1.0/thing-1.0.pom' else 404
        else:
            code = 500
        self.send_response(code)
        if code == 429 and kind not in ('plain', 'still'):
            self.send_header('Retry-After', {'slow': '100', 'octal': '08', 'huge': '9223372036854775808'}.get(kind, '1'))
        self.end_headers()
    def do_HEAD(self): self.answer(False)
    def do_GET(self): self.answer(True)
    def log_message(self, *a): pass
s = http.server.ThreadingHTTPServer(('127.0.0.1', 0), H)
print(s.server_address[1], flush=True)
s.serve_forever()
PY
python3 -I "$d/server.py" > "$d/port" &
server=$!
for _ in $(seq 300); do [ -s "$d/port" ] && break; sleep 0.1; done
[ -s "$d/port" ] || { echo "FAILED: the test server didn't start in 30 s"; exit 1; }
base="http://127.0.0.1:$(cat "$d/port")"

fail=0
check() {   # check <name> <expected exit> <expected text> <host path> [budget, s] [file type]
  local rc=0
  out=$(ON_CENTRAL_HOST="$base/$4" ON_CENTRAL_MAX_WAIT=1 ON_CENTRAL_BUDGET="${5:-3}" \
        "$here/on-central.sh" org.example thing 1.0 ${6:+"$6"} 2>&1) || rc=$?
  if [ "$rc" = "$2" ] && grep -q "$3" <<< "$out"; then echo "ok: $1"
  else echo "FAILED: $1 (exit $rc, wanted $2 and \"$3\")"; echo "$out"; fail=1; fi
}
check "throttled, then there" 0 "is on Maven Central" later
check "throttled past five tries, then there" 0 "is on Maven Central" long 8
check "throttled without Retry-After, then there" 0 "is on Maven Central" plain
check "throttled to the end" 2 "kept us waiting (3 s" busy
# and by the server's 429s with Retry-After, not a server that's down or a path it doesn't know (a backoff gives 3 s too)
grep -q "answered 429 with retry-after 1 (try 4 of 8)" <<< "$out" && grep -q "Maven Central asked for 1 s more" <<< "$out" \
  || { echo "FAILED: throttled to the end, by the server's 429s"; fail=1; }
check "the backoff past what's left" 2 "the backoff wants 1 s more" still 1
# and by the server's 429s without Retry-After: a server that's down gives the same backoff message
grep -q "answered 429 (try 2 of 8)" <<< "$out" \
  || { echo "FAILED: the backoff past what's left, by the server's 429s"; fail=1; }
check "a Retry-After past what's left" 2 "asked for 100 s more" slow
check "a Retry-After of 08, in base 10" 2 "asked for 8 s more" octal
check "a Retry-After too long for bash's arithmetic" 2 "asked for 9223372036854775808 s more" huge
check "a plain 404" 1 "isn't on Maven Central" gone
check "a POM, asked for" 0 "is on Maven Central" pomonly 3 pom
check "the jar, by default" 1 "isn't on Maven Central" pomonly
check "a file type it doesn't know" 2 "no file type war" gone 3 war
# one host: the probe's code (comments aside) has no URL but repo1's, and names no other route to Central
code=$(grep -v '^[[:space:]]*#' "$here/on-central.sh")
urls=$(grep -oE 'https?://[^/"}[:space:]]+' <<< "$code" | sort -u)
if [ "$urls" = "https://repo1.maven.org" ] && ! grep -qE 'repo\.maven\.apache\.org|search\.maven\.org|maven-central\.storage' <<< "$code"
then echo "ok: one host"; else echo "FAILED: on-central.sh has another route to Maven Central: $urls"; fail=1; fi
exit $fail
