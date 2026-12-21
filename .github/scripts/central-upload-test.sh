#!/usr/bin/env bash
# central-upload.sh against a Central Portal made up here (a local HTTP server playing a script of answers): an upload
# validated and published, 429s waited out, a deployment the Portal fails, a re-run that waits on the earlier attempt's
# deployment or uploads again after it failed, and the budget running out. Then central-publish.sh, the step around it,
# with the real probe (on-central.sh, asking this Portal first) and a repo1 that answers 429 to every request (#1126).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
server=
trap '[ -z "$server" ] || kill "$server" 2> /dev/null; rm -rf "${d:?}"' EXIT
command -v jq > /dev/null || { echo "central-upload-test.sh needs jq"; exit 1; }

# The fake Portal: each request takes the next answer from $d/script (one JSON object a line: code, body, retry), and
# logs its path and Authorization header to $d/log
cat > "$d/portal.py" <<'EOF'
import http.server, json, sys
d = sys.argv[1]
class H(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        n = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(n)
        with open(d + '/log', 'a') as log:
            log.write(self.path + ' ' + self.headers.get('Authorization', '-') + (' bundle' if b'name="bundle"' in body else '') + '\n')
        lines = open(d + '/script').read().splitlines()
        a = json.loads(lines[0]) if lines else {'code': 500, 'body': 'script ran out'}
        open(d + '/script', 'w').write('\n'.join(lines[1:]) + ('\n' if len(lines) > 1 else ''))
        out = a['body'] if isinstance(a['body'], str) else json.dumps(a['body'])
        self.send_response(a['code'])
        if 'retry' in a: self.send_header('Retry-After', str(a['retry']))
        self.send_header('Content-Length', str(len(out)))
        self.end_headers()
        self.wfile.write(out.encode())
    do_GET = do_POST
    # repo1.maven.org, throttling: every HEAD is a 429, logged, and takes no answer from the script
    def do_HEAD(self):
        with open(d + '/log', 'a') as log: log.write('HEAD ' + self.path + '\n')
        self.send_response(429); self.send_header('Retry-After', '0'); self.end_headers()
    def log_message(self, *args): pass
s = http.server.HTTPServer(('127.0.0.1', 0), H)
open(d + '/port', 'w').write(str(s.server_port))
s.serve_forever()
EOF
python3 -I "$d/portal.py" "$d" & server=$!
for _ in $(seq 50); do [ -s "$d/port" ] && break; sleep 0.1; done
port=$(cat "$d/port")
export CENTRAL_PORTAL_URL="http://127.0.0.1:$port" CENTRAL_POLL=0 CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass
echo bundle > "$d/bundle.zip"
id=0123abcd-4567-89ef-0123-456789abcdef
st() { printf '{"code": 200, "body": {"deploymentId": "%s", "deploymentState": "%s"%s}}\n' "$id" "$1" "${2:-}"; }
up() { printf '{"code": 201, "body": "%s"}\n' "$id"; }
expect() {   # <exit> <text> [id file]
  local want=$1 text=$2 got=0   # $out stays for a closer look
  : > "$d/log"
  out=$("$here/central-upload.sh" "$d/bundle.zip" 1.2.3 ${3:+"$3"} 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: expected $want and '$text', got $got: $out"; exit 1; }
  # a Portal answer's body (BODY-MARKER in those that err) and the token never reach the output
  ! grep -qF -e BODY-MARKER -e secret-pass -e "$(printf user:secret-pass | base64)" <<< "$out" \
      || { echo "FAILED: a Portal answer's body or the token in the output: $out"; exit 1; }
}

{ up; st PENDING; st VALIDATING; st VALIDATED; st PUBLISHING; } > "$d/script"
expect 0 "Deployment $id is PUBLISHING" "$d/id"
[ "$(cat "$d/id")" = "$id" ] || { echo "FAILED: the id file"; exit 1; }
head -1 "$d/log" | grep -q "^/api/v1/publisher/upload?name=fornax4j-1.2.3&publishingType=AUTOMATIC Bearer $(printf user:secret-pass | base64) bundle$" \
    || { echo "FAILED: the upload request: $(head -1 "$d/log")"; exit 1; }
[ "$(grep -c "status?id=$id" "$d/log")" = 4 ] || { echo "FAILED: the status requests: $(cat "$d/log")"; exit 1; }

# 429s, with and without Retry-After, are waited out on the same host
{ printf '{"code": 429, "body": "slow down", "retry": 1}\n'; up; printf '{"code": 503, "body": "busy", "retry": 0}\n'; st PUBLISHED; } > "$d/script"
expect 0 "answered 503 to /api/v1/publisher/status?id=$id (try 1 of 7) with retry-after 0"
{ printf '{"code": 429, "body": "slow down", "retry": 1}\n'; up; st PUBLISHED; } > "$d/script"
expect 0 "answered 429 to /api/v1/publisher/upload?name=fornax4j-1.2.3&publishingType=AUTOMATIC (try 1 of 7) with retry-after 1"
# a Retry-After of "01" is 1 s in base 10 (not octal "08"'s error); one past the budget, or past bash's arithmetic, gives up at once
{ printf '{"code": 429, "body": "slow down", "retry": "08"}\n'; up; st PUBLISHED; } > "$d/script"
CENTRAL_UPLOAD_BUDGET=1 expect 2 "answered 429 to /api/v1/publisher/upload"
grep -q "value too great" <<< "$out" && { echo "FAILED: Retry-After 08 read as octal: $out"; exit 1; }
{ printf '{"code": 429, "body": "slow down", "retry": "01"}\n'; up; st PUBLISHED; } > "$d/script"
expect 0 "with retry-after 01: waiting 1 s"
{ printf '{"code": 429, "body": "slow down", "retry": "99999999999999999999"}\n'; up; st PUBLISHED; } > "$d/script"
expect 2 "kept on; run the job again"

# the Portal fails it: its errors are printed
{ up; st FAILED ', "errors": {"pkg:maven/org.fornax4j/fornax-core@1.2.3": ["Missing signature for file: fornax-core-1.2.3.jar"]}'; } > "$d/script"
expect 1 "Missing signature for file: fornax-core-1.2.3.jar"
# each error line cut to 300 characters
long=$(printf 'x%.0s' $(seq 400))
{ up; st FAILED ", \"errors\": {\"k\": [\"$long\"]}"; } > "$d/script"
expect 1 "failed deployment $id"
[ "$(awk '{ if (length > n) n = length } END { print n }' <<< "$out")" = 300 ] || { echo "FAILED: an error line not cut to 300: $out"; exit 1; }
# it refuses the upload
printf '{"code": 400, "body": "bad bundle BODY-MARKER"}\n' > "$d/script"; expect 1 "refused the bundle (400)"
printf '{"code": 201, "body": "<html>BODY-MARKER"}\n' > "$d/script"; expect 1 "isn't a deployment id"

# a re-run: an earlier attempt's deployment is waited on, not uploaded again; one that FAILED is uploaded again
echo "$id" > "$d/id"; { st VALIDATED; st PUBLISHING; } > "$d/script"
expect 0 "waiting on it, not uploading again" "$d/id"
! grep -q bundle "$d/log" || { echo "FAILED: a re-run uploaded again: $(cat "$d/log")"; exit 1; }
{ st FAILED; up; st PUBLISHING; } > "$d/script"; expect 0 "FAILED: uploading the bundle again" "$d/id"
grep -q bundle "$d/log" || { echo "FAILED: no upload after a FAILED deployment"; exit 1; }
# an id the Portal doesn't know, or an answer without a state: failed, not uploaded again; a state it doesn't know is waited on
echo "$id" > "$d/id"; printf '{"code": 404, "body": "no such deployment BODY-MARKER"}\n' > "$d/script"; expect 1 "answered 404 for deployment $id" "$d/id"
! grep -q bundle "$d/log" || { echo "FAILED: uploaded after a 404: $(cat "$d/log")"; exit 1; }
printf '{"code": 200, "body": {"deploymentId": "x", "note": "BODY-MARKER"}}\n' > "$d/script"; expect 1 "has no deploymentState" "$d/id"
# a deploymentState that isn't a word (an object): failed, and none of it printed
printf '{"code": 200, "body": {"deploymentState": {"x": "BODY-MARKER"}}}\n' > "$d/script"; expect 1 "has no deploymentState" "$d/id"
{ st SOMETHING_NEW; st SOMETHING_NEW; st PUBLISHED; } > "$d/script"; expect 0 "is SOMETHING_NEW, which this script doesn't know" "$d/id"
# an id file that holds no id (blank, or garbled): stopped, the Portal not asked, nothing uploaded
for bad in '  ' 'not an id'; do
  echo "$bad" > "$d/bad-id"; : > "$d/script"; expect 1 "doesn't hold a deployment id" "$d/bad-id"
  [ ! -s "$d/log" ] || { echo "FAILED: asked the Portal with an id file that holds no id: $(cat "$d/log")"; exit 1; }
done

# the budget: a Portal that keeps answering 429, or a deployment that stays VALIDATING
for _ in 1 2 3 4 5 6 7; do printf '{"code": 429, "body": "no", "retry": 0}\n'; done > "$d/script"; expect 2 "kept on; run the job again"
{ up; for _ in $(seq 20); do st VALIDATING; done; } > "$d/script"
CENTRAL_UPLOAD_BUDGET=1 CENTRAL_POLL=1 expect 2 "still VALIDATING past this step's budget"

# a 5xx to the upload itself isn't asked again: the Portal may have taken it
printf '{"code": 502, "body": "bad gateway"}\n' > "$d/script"; expect 2 "may or may not have taken the bundle"
[ "$(grep -c bundle "$d/log")" = 1 ] || { echo "FAILED: the upload was sent again after a 502: $(cat "$d/log")"; exit 1; }
# nor after a dropped connection (here, none at all): once, then exit 2
CENTRAL_PORTAL_URL=http://127.0.0.1:1 expect 2 "answered 000 to the upload, so it may or may not have taken the bundle"
grep -q "try 1 of 7" <<< "$out" && { echo "FAILED: the upload was tried again after a dropped connection: $out"; exit 1; }
CENTRAL_PORTAL_PASSWORD='' expect 1 "must be set"

# central-publish.sh: repo1 throttles throughout (ON_CENTRAL_HOST, this server's HEAD), briefly
export ON_CENTRAL_HOST="$CENTRAL_PORTAL_URL/maven2" ON_CENTRAL_TRIES=3 ON_CENTRAL_MAX_WAIT=0
pub() { printf '{"code": 200, "body": {"published": %s}}\n' "$1"; }
publish() {   # <exit> <text> [id file]
  local want=$1 text=$2 got=0
  : > "$d/log"
  out=$("$here/central-publish.sh" "$d/bundle.zip" 1.2.3 "$3" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: publish: expected $want and '$text', got $got: $out"; exit 1; }
  ! grep -qF -e secret-pass -e "$(printf user:secret-pass | base64)" <<< "$out" || { echo "FAILED: the token in central-publish.sh's output: $out"; exit 1; }
}
# an id from an earlier attempt, repo1 throttling: no probe at all, and no upload; the deployment is waited on
echo "$id" > "$d/id"; { st PUBLISHING; st PUBLISHING; } > "$d/script"
publish 0 "not asking whether Fornax4j 1.2.3 is on Maven Central" "$d/id"
[[ $out == *"Deployment $id is PUBLISHING"* ]] || { echo "FAILED: publish with an id didn't wait on it: $out"; exit 1; }
! grep -qE '^HEAD |published\?' "$d/log" || { echo "FAILED: publish with an id probed: $(cat "$d/log")"; exit 1; }
! grep -q bundle "$d/log" || { echo "FAILED: publish with an id uploaded: $(cat "$d/log")"; exit 1; }
# an id file that holds no id: no probe, and no upload
echo garbled > "$d/bad-id"; : > "$d/script"
publish 1 "doesn't hold a deployment id" "$d/bad-id"
[ ! -s "$d/log" ] || { echo "FAILED: publish with an id file that holds no id asked or uploaded: $(cat "$d/log")"; exit 1; }
# no id, the Portal says not published: one upload, and repo1 isn't asked
rm -f "$d/id"; { pub false; up; st PUBLISHING; } > "$d/script"
publish 0 "isn't on Maven Central (the Central Portal says it isn't published)" "$d/new/id"
head -1 "$d/log" | grep -q "^/api/v1/publisher/published?namespace=org.fornax4j&name=fornax-core&version=1.2.3 Bearer " \
    || { echo "FAILED: publish didn't ask the Portal first: $(cat "$d/log")"; exit 1; }
[ "$(grep -c bundle "$d/log")" = 1 ] && ! grep -q '^HEAD ' "$d/log" || { echo "FAILED: publish, not published: $(cat "$d/log")"; exit 1; }
[ "$(cat "$d/new/id")" = "$id" ] || { echo "FAILED: publish's id file"; exit 1; }
# no id, the Portal says published: nothing uploaded
rm -rf "$d/new"; pub true > "$d/script"
publish 0 "already on Maven Central; not uploading it again" "$d/new/id"
! grep -q bundle "$d/log" || { echo "FAILED: publish uploaded what the Portal has: $(cat "$d/log")"; exit 1; }
# no id, the Portal erring and repo1 throttling: can't tell, a stop, and no upload
for _ in 1 2 3 4 5 6 7; do printf '{"code": 500, "body": "no", "retry": 0}\n'; done > "$d/script"
publish 2 "Couldn't tell whether Fornax4j 1.2.3 is on Maven Central" "$d/new/id"
[ "$(grep -c '^HEAD /maven2/org/fornax4j/fornax-core/1.2.3/fornax-core-1.2.3.jar' "$d/log")" = 3 ] || { echo "FAILED: publish didn't fall back to repo1: $(cat "$d/log")"; exit 1; }
! grep -q bundle "$d/log" && [ ! -e "$d/new/id" ] || { echo "FAILED: publish uploaded when it couldn't tell: $(cat "$d/log")"; exit 1; }
[[ $out == *"answered 429"* && $out == *"which isn't saying it's not there"* ]] || { echo "FAILED: publish's repo1 throttle: $out"; exit 1; }
echo "central-upload.sh: all pass"
