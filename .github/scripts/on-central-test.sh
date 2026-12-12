#!/usr/bin/env bash
# Tests on-central.sh against a local server: a repository that throttles and then has the jar (with Retry-After and
# without), one that throttles to the end, one that asks for longer than the probe waits, and one that plainly hasn't
# it. Waits are shortened through ON_CENTRAL_MAX_WAIT and ON_CENTRAL_BUDGET.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'kill "$server" 2>/dev/null || true; rm -rf "$d"' EXIT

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
        elif kind in ('busy', 'slow'):   # throttled every time
            code = 429
        elif kind == 'gone':     # plainly not there
            code = 404
        else:
            code = 500
        self.send_response(code)
        if code == 429 and kind != 'plain': self.send_header('Retry-After', '100' if kind == 'slow' else '1')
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
for _ in $(seq 50); do [ -s "$d/port" ] && break; sleep 0.1; done
base="http://127.0.0.1:$(cat "$d/port")"

fail=0
check() {   # check <name> <expected exit> <expected text> <host path> [budget, s]
  local rc=0 out
  out=$(ON_CENTRAL_HOST="$base/$4" ON_CENTRAL_MAX_WAIT=1 ON_CENTRAL_BUDGET="${5:-3}" \
        "$here/on-central.sh" org.example thing 1.0 2>&1) || rc=$?
  if [ "$rc" = "$2" ] && grep -q "$3" <<< "$out"; then echo "ok: $1"
  else echo "FAILED: $1 (exit $rc, wanted $2 and \"$3\")"; echo "$out"; fail=1; fi
}
check "throttled, then there" 0 "is on Maven Central" later
check "throttled past five tries, then there" 0 "is on Maven Central" long 8
check "throttled without Retry-After, then there" 0 "is on Maven Central" plain
check "throttled to the end" 2 "kept us waiting (3 s" busy
check "a Retry-After past what's left" 2 "asked for 100 s more" slow
check "a plain 404" 1 "isn't on Maven Central" gone
# one host: nothing in the probe names another route to Central to fall back to
if grep -nE 'repo\.maven\.apache\.org|search\.maven\.org|maven-central\.storage' "$here/on-central.sh"; then
  echo "FAILED: on-central.sh names another route to Maven Central"; fail=1
else echo "ok: one host"; fi
exit $fail
