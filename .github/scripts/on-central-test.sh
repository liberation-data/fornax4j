#!/usr/bin/env bash
# Tests on-central.sh against a local server: a repository that throttles and then has the jar (with Retry-After and
# without), one that throttles to the end, one that asks for longer than the probe waits (or for more than bash's
# arithmetic holds, or with a leading zero), and one that plainly hasn't it. Waits are shortened through ON_CENTRAL_MAX_WAIT and ON_CENTRAL_BUDGET.
# Then, with the publish token set, the Central Portal asked first (a stand-in for central-portal.sh): its yes or no
# is the answer, and repo1 is asked only when it can't tell.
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
grep -q "answered 429 with retry-after 1 (try 4 of 8)" <<< "$out" && grep -q "repo1.maven.org asked for 1 s more" <<< "$out" \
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
# the Central Portal first, with the token: a stand-in that answers as $d/portal-rc says and logs its arguments
cat > "$d/portal" <<EOF
#!/bin/sh
echo "\$*" >> "$d/portal-log"
echo "the stand-in Portal's answer"
exit \$(cat "$d/portal-rc")
EOF
chmod +x "$d/portal"
portal() {   # portal <name> <Portal's exit> <expected exit> <expected text> <host path>
  : > "$d/portal-log"; echo "$2" > "$d/portal-rc"
  CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass ON_CENTRAL_PORTAL=$d/portal check "$1" "$3" "$4" "$5"
  [ "$(cat "$d/portal-log")" = "published org.example thing 1.0" ] || { echo "FAILED: $1, the Portal asked: $(cat "$d/portal-log")"; fail=1; }
}
# gone would be a 404 and later a 200 from repo1: the Portal's answer wins, so repo1 isn't asked
portal "the Portal says published" 0 0 "is on Maven Central (the Central Portal says it is published)" gone
portal "the Portal says not published" 1 1 "isn't on Maven Central (the Central Portal says it isn't published)" later
portal "the Portal can't tell: repo1, which has it" 2 0 "is on Maven Central (repo1.maven.org)" later
grep -q "The Central Portal couldn't tell whether thing 1.0 is published (the stand-in Portal's answer): asking repo1.maven.org" <<< "$out" \
  || { echo "FAILED: the fallback to repo1 isn't said"; fail=1; }
portal "the Portal can't tell, and repo1 throttles to the end: can't tell, not missing" 2 2 "repo1.maven.org kept us waiting" busy
! grep -q secret-pass <<< "$out" || { echo "FAILED: the password in the output"; fail=1; }
# without the token the Portal isn't asked
: > "$d/portal-log"
ON_CENTRAL_PORTAL=$d/portal CENTRAL_PORTAL_USERNAME='' check "no token: repo1 alone" 1 "a 404 from repo1.maven.org" gone
[ ! -s "$d/portal-log" ] || { echo "FAILED: the Portal was asked without the token"; fail=1; }
# ON_CENTRAL_TRIES: more tries than the default 8
check "more tries, asked for" 0 "is on Maven Central" long 20
out=$(ON_CENTRAL_HOST="$base/busy" ON_CENTRAL_MAX_WAIT=1 ON_CENTRAL_BUDGET=30 ON_CENTRAL_TRIES=3 "$here/on-central.sh" org.example thing 1.0 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && grep -q "(try 3 of 3)" <<< "$out" && echo "ok: ON_CENTRAL_TRIES" || { echo "FAILED: ON_CENTRAL_TRIES: $rc $out"; fail=1; }
# not numbers: couldn't tell, never bash's own exit 1 ("isn't there")
ON_CENTRAL_TRIES=many check "a count that isn't a number" 2 "are seconds and a count" gone
out=$(ON_CENTRAL_HOST="$base/gone" ON_CENTRAL_BUDGET=5m "$here/on-central.sh" org.example thing 1.0 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && grep -q "are seconds and a count" <<< "$out" && echo "ok: a budget that isn't a number" || { echo "FAILED: a budget that isn't a number: $rc $out"; fail=1; }
# the real central-portal.sh on GitHub, no Portal to be had: the token's ::add-mask:: reaches the log on a line of its
# own, and the token is on no other line (on-central.sh prints what the Portal said when it couldn't tell)
bearer=$(printf user:secret-pass | base64)
out=$(GITHUB_ACTIONS=true CENTRAL_PORTAL_URL=http://127.0.0.1:1 CENTRAL_PORTAL_BUDGET=1 CENTRAL_PORTAL_USERNAME=user \
      CENTRAL_PORTAL_PASSWORD=secret-pass ON_CENTRAL_HOST="$base/gone" "$here/on-central.sh" org.example thing 1.0 2>&1) && rc=0 || rc=$?
if [ "$rc" = 1 ] && grep -qx "::add-mask::$bearer" <<< "$out" && ! grep -v '^::add-mask::' <<< "$out" | grep -qF -e "$bearer" -e secret-pass
then echo "ok: the token masked, and on no other line"; else echo "FAILED: the token's mask, or the token in the output: $rc $out"; fail=1; fi
# one host: the probe's code (comments aside) has no URL but repo1's, and names no other route to Central
code=$(grep -v '^[[:space:]]*#' "$here/on-central.sh")
urls=$(grep -oE 'https?://[^/"}[:space:]]+' <<< "$code" | sort -u)
if [ "$urls" = "https://repo1.maven.org" ] && ! grep -qE 'repo\.maven\.apache\.org|search\.maven\.org|maven-central\.storage' <<< "$code"
then echo "ok: one host"; else echo "FAILED: on-central.sh has another route to Maven Central: $urls"; fail=1; fi
exit $fail
