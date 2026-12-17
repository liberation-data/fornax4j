#!/usr/bin/env bash
# central-upload.sh against a Central Portal made up here (a local HTTP server playing a script of answers): an upload
# validated and published, 429s waited out, a deployment the Portal fails, a re-run that waits on the earlier attempt's
# deployment or uploads again after it failed, and the budget running out.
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
# it refuses the upload
printf '{"code": 400, "body": "bad bundle"}\n' > "$d/script"; expect 1 "refused the bundle (400): bad bundle"
printf '{"code": 201, "body": "<html>"}\n' > "$d/script"; expect 1 "isn't a deployment id"

# a re-run: an earlier attempt's deployment is waited on, not uploaded again; one that FAILED is uploaded again
echo "$id" > "$d/id"; { st VALIDATED; st PUBLISHING; } > "$d/script"
expect 0 "waiting on it, not uploading again" "$d/id"
! grep -q bundle "$d/log" || { echo "FAILED: a re-run uploaded again: $(cat "$d/log")"; exit 1; }
{ st FAILED; up; st PUBLISHING; } > "$d/script"; expect 0 "FAILED: uploading the bundle again" "$d/id"
grep -q bundle "$d/log" || { echo "FAILED: no upload after a FAILED deployment"; exit 1; }
# an id the Portal doesn't know, or an answer without a state: failed, not uploaded again; a state it doesn't know is waited on
echo "$id" > "$d/id"; printf '{"code": 404, "body": "no such deployment"}\n' > "$d/script"; expect 1 "answered 404 for deployment $id: no such deployment" "$d/id"
! grep -q bundle "$d/log" || { echo "FAILED: uploaded after a 404: $(cat "$d/log")"; exit 1; }
printf '{"code": 200, "body": {"deploymentId": "x"}}\n' > "$d/script"; expect 1 "has no deploymentState" "$d/id"
{ st SOMETHING_NEW; st SOMETHING_NEW; st PUBLISHED; } > "$d/script"; expect 0 "is SOMETHING_NEW, which this script doesn't know" "$d/id"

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
echo "central-upload.sh: all pass"
