#!/usr/bin/env bash
# central-portal.sh against a Central Portal made up here (a local HTTP server playing a script of answers): published
# or not, the Portal erring or throttling (couldn't tell, never "not published"), an answer it can't read, waiting on a
# deployment until PUBLISHED or FAILED, waiting on the component without one, and the budget running out. Throughout:
# the token is on no command line and in no output, and nothing of the Portal's answers is printed but their state.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
server=
trap '[ -z "$server" ] || kill "$server" 2> /dev/null; rm -rf "${d:?}"' EXIT
command -v jq > /dev/null || { echo "central-portal-test.sh needs jq"; exit 1; }

# The fake Portal: each request takes the next answer from $d/script (one JSON object a line: code, body, retry), and
# logs its method, path and Authorization header to $d/log
cat > "$d/portal.py" <<'EOF'
import http.server, json, sys, time
d = sys.argv[1]
class H(http.server.BaseHTTPRequestHandler):
    def answer(self):
        n = int(self.headers.get('Content-Length') or 0)
        self.rfile.read(n)
        with open(d + '/log', 'a') as log:
            log.write(self.command + ' ' + self.path + ' ' + self.headers.get('Authorization', '-') + '\n')
        lines = open(d + '/script').read().splitlines()
        a = json.loads(lines[0]) if lines else {'code': 500, 'body': 'script ran out'}
        open(d + '/script', 'w').write('\n'.join(lines[1:]) + ('\n' if len(lines) > 1 else ''))
        out = a['body'] if isinstance(a['body'], str) else json.dumps(a['body'])
        # a Portal that stalls: no answer for that many seconds (the client may have given up)
        time.sleep(a.get('stall', 0))
        try:
            self.send_response(a['code'])
            if 'retry' in a: self.send_header('Retry-After', str(a['retry']))
            self.send_header('Content-Length', str(len(out)))
            self.end_headers()
            self.wfile.write(out.encode())
        except OSError: pass
    do_GET = do_POST = answer
    def log_message(self, *args): pass
s = http.server.HTTPServer(('127.0.0.1', 0), H)
open(d + '/port', 'w').write(str(s.server_port))
s.serve_forever()
EOF
python3 -I "$d/portal.py" "$d" & server=$!
for _ in $(seq 50); do [ -s "$d/port" ] && break; sleep 0.1; done
port=$(cat "$d/port")

# curl, as the script runs it: its command line logged, to show the token isn't on it
mkdir "$d/bin"
cat > "$d/bin/curl" <<EOF
#!/bin/sh
echo "\$*" >> "$d/argv"
exec $(command -v curl) "\$@"
EOF
chmod +x "$d/bin/curl"

export PATH="$d/bin:$PATH" CENTRAL_PORTAL_URL="http://127.0.0.1:$port" CENTRAL_POLL=0 \
       CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass
bearer=$(printf user:secret-pass | base64)
id=0123abcd-4567-89ef-0123-456789abcdef
# a marker in every answer's body: none of it may reach the output
pub() { printf '{"code": 200, "body": {"published": %s, "note": "BODY-MARKER"}}\n' "$1"; }
st() { printf '{"code": 200, "body": {"deploymentId": "%s", "deploymentState": "%s", "note": "BODY-MARKER"}}\n' "$id" "$1"; }
fail=0
expect() {   # expect <name> <exit> <text> <args...>
  local name=$1 want=$2 text=$3 got=0; shift 3
  : > "$d/log"; : > "$d/argv"
  out=$("$here/central-portal.sh" "$@" 2>&1) || got=$?
  if [ "$got" = "$want" ] && [[ $out == *"$text"* ]]; then echo "ok: $name"
  else echo "FAILED: $name (expected $want and '$text', got $got): $out"; fail=1; fi
  # nothing secret, and nothing of the Portal's bodies, in what it printed or on curl's command line
  if grep -qF -e secret-pass -e "$bearer" -e BODY-MARKER <<< "$out" || grep -qF -e secret-pass -e "$bearer" "$d/argv"; then
    echo "FAILED: $name: the token or a Portal answer was printed or on a command line: $out / $(cat "$d/argv")"; fail=1
  fi
}

pub true > "$d/script"
expect "published" 0 "The Central Portal says fornax-core 1.2.3 is published" published org.fornax4j fornax-core 1.2.3
[ "$(cat "$d/log")" = "GET /api/v1/publisher/published?namespace=org.fornax4j&name=fornax-core&version=1.2.3 Bearer $bearer" ] \
    || { echo "FAILED: the published request: $(cat "$d/log")"; fail=1; }
pub false > "$d/script"
expect "not published" 1 "The Central Portal says fornax-core 1.2.3 isn't published" published org.fornax4j fornax-core 1.2.3

# couldn't tell, never "not published": 5xx and 429 to the end, a refusal, an answer it can't read, no token
for _ in 1 2 3 4 5 6 7; do printf '{"code": 500, "body": "BODY-MARKER", "retry": 0}\n'; done > "$d/script"
expect "a Portal erring to the end" 2 "answered 500 to /api/v1/publisher/published" published org.fornax4j fornax-core 1.2.3
[ "$(wc -l < "$d/log")" = 7 ] || { echo "FAILED: a Portal erring: $(wc -l < "$d/log") tries, not 7"; fail=1; }
[[ $out != *"::error::"* ]] || { echo "FAILED: couldn't tell is the caller's to judge, not an error here: $out"; fail=1; }
for _ in 1 2 3 4 5 6 7; do printf '{"code": 429, "body": "BODY-MARKER", "retry": 0}\n'; done > "$d/script"
expect "a Portal throttling to the end" 2 "answered 429" published org.fornax4j fornax-core 1.2.3
{ printf '{"code": 429, "body": "BODY-MARKER", "retry": 0}\n'; pub true; } > "$d/script"
expect "a throttle waited out" 0 "is published" published org.fornax4j fornax-core 1.2.3
printf '{"code": 401, "body": {"message": "BODY-MARKER"}}\n' > "$d/script"
expect "a refusal" 2 "answered 401 to whether fornax-core 1.2.3 is published" published org.fornax4j fornax-core 1.2.3
printf '{"code": 200, "body": "<html>BODY-MARKER</html>"}\n' > "$d/script"
expect "an answer it can't read" 2 "has no published: true or false" published org.fornax4j fornax-core 1.2.3
printf '{"code": 200, "body": {"published": "yes"}}\n' > "$d/script"
expect "published, but not a boolean" 2 "has no published: true or false" published org.fornax4j fornax-core 1.2.3
CENTRAL_PORTAL_PASSWORD='' expect "no token" 2 "must be set" published org.fornax4j fornax-core 1.2.3
[ ! -s "$d/log" ] || { echo "FAILED: asked the Portal without a token"; fail=1; }
CENTRAL_PORTAL_URL=http://127.0.0.1:1 CENTRAL_PORTAL_BUDGET=1 expect "no Portal at all" 2 "answered 000" published org.fornax4j fornax-core 1.2.3
# a Portal that stalls: each try is cut off at the budget, not held for curl's 10 minutes
printf '{"code": 200, "body": {"published": true}, "stall": 4}\n' > "$d/script"
start=$SECONDS
CENTRAL_PORTAL_BUDGET=1 expect "a Portal that stalls" 2 "answered 000" published org.fornax4j fornax-core 1.2.3
(( SECONDS - start < 4 )) || { echo "FAILED: a stalled Portal held the check past its budget: $(( SECONDS - start )) s"; fail=1; }
sleep 4   # the server, done stalling

# wait, with the publish job's deployment id: until PUBLISHED
echo "$id" > "$d/id"
{ st PUBLISHING; st PUBLISHING; st PUBLISHED; } > "$d/script"
expect "a deployment, until PUBLISHED" 0 "deployment $id (Fornax4j 1.2.3) is PUBLISHED" wait org.fornax4j fornax-bom 1.2.3 "$d/id"
[ "$(grep -c "^POST /api/v1/publisher/status?id=$id Bearer $bearer$" "$d/log")" = 3 ] || { echo "FAILED: the status requests: $(cat "$d/log")"; fail=1; }
grep -q "deployment $id is PUBLISHING: asking again" <<< "$out" || { echo "FAILED: the wait isn't said: $out"; fail=1; }
st FAILED > "$d/script"
expect "a deployment that FAILED" 1 "FAILED" wait org.fornax4j fornax-bom 1.2.3 "$d/id"
for _ in $(seq 20); do st PUBLISHING; done > "$d/script"
CENTRAL_PORTAL_BUDGET=1 CENTRAL_POLL=1 expect "still PUBLISHING past the budget" 2 "is PUBLISHING, after 0 minutes: couldn't tell" wait org.fornax4j fornax-bom 1.2.3 "$d/id"
for _ in 1 2 3 4 5 6 7; do printf '{"code": 503, "body": "BODY-MARKER", "retry": 0}\n'; done > "$d/script"
expect "a deployment's status erring to the end" 2 "answered 503 to /api/v1/publisher/status" wait org.fornax4j fornax-bom 1.2.3 "$d/id"
# couldn't tell, never FAILED: a status the Portal refuses, or one without a state (here an object: none of it printed)
printf '{"code": 404, "body": "BODY-MARKER"}\n' > "$d/script"
expect "a deployment the Portal doesn't know" 2 "answered 404 for deployment $id" wait org.fornax4j fornax-bom 1.2.3 "$d/id"
printf '{"code": 200, "body": {"deploymentState": ["BODY-MARKER"]}}\n' > "$d/script"
expect "a deployment's status without a state" 2 "has no deploymentState" wait org.fornax4j fornax-bom 1.2.3 "$d/id"
[[ $out != *"::error::"* ]] || { echo "FAILED: a deployment's couldn't tell is the caller's to judge, not an error here: $out"; fail=1; }
echo 'not an id' > "$d/bad-id"
expect "an id file without an id" 2 "doesn't hold a deployment id" wait org.fornax4j fornax-bom 1.2.3 "$d/bad-id"

# wait, without an id (none kept, or none given): until the component is published
{ pub false; pub false; pub true; } > "$d/script"
expect "the component, until published" 0 "fornax-bom 1.2.3 is published" wait org.fornax4j fornax-bom 1.2.3 "$d/no-such-file"
[ "$(grep -c '^GET /api/v1/publisher/published?namespace=org.fornax4j&name=fornax-bom&version=1.2.3 ' "$d/log")" = 3 ] \
    || { echo "FAILED: the published requests: $(cat "$d/log")"; fail=1; }
printf '{"code": 401, "body": "BODY-MARKER"}\n' > "$d/script"
expect "the component, the Portal refusing" 2 "answered 401" wait org.fornax4j fornax-bom 1.2.3

expect "no mode" 2 "usage:" check org.fornax4j fornax-bom 1.2.3
# not numbers: couldn't tell, never bash's own exit 1 ("not published")
CENTRAL_PORTAL_BUDGET=2m expect "a budget that isn't a number" 2 "are seconds" published org.fornax4j fornax-bom 1.2.3
CENTRAL_POLL=x1 expect "a poll that isn't a number" 2 "are seconds" wait org.fornax4j fornax-bom 1.2.3
expect "no version" 2 "usage:" published org.fornax4j fornax-bom
exit $fail
