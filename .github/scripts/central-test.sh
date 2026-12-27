#!/usr/bin/env bash
# central.sh against a stand-in for the Central Portal, repo1.maven.org and GitHub's artifacts API: a local python3
# http.server that plays a script of answers (429, 5xx, a stall, garbage, a body with workflow commands in it) and,
# with the script empty, serves repo1's files from a folder. Throughout, for every run: exit 0 only with one answer in
# GITHUB_OUTPUT (and none otherwise), the token on no command line (a curl on PATH logs argv) and in no output, and
# nothing of a body or a Retry-After in the log.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
server="" server2=""
trap '[ -z "$server" ] || kill "$server" 2> /dev/null; [ -z "$server2" ] || kill "$server2" 2> /dev/null; rm -rf "${d:?}"' EXIT
command -v jq > /dev/null || { echo "central-test.sh needs jq"; exit 1; }
command -v openssl > /dev/null || { echo "central-test.sh needs openssl (the redirect tests' https stub)"; exit 1; }
# not GitHub's, even on CI: the hosts may be replaced only off Actions or in a dry run (tested below)
unset GITHUB_ACTIONS GITHUB_EVENT_NAME CENTRAL_DRY_RUN GITHUB_OUTPUT CENTRAL_POLL GH_TOKEN CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD

# The stand-in: each request takes the next answer from $d/script (one JSON object a line: code, body or file, retry,
# stall, raw, location), and logs its method, path, Authorization header and body length to $d/log. With no answer left,
# a path under /maven2/ is a file in $d/repo (200, or 404); anything else is a 500. Given a certificate and its key
# after the dir, it speaks https (the redirect tests' second stub).
cat > "$d/server.py" <<'EOF'
import http.server, json, os, sys, time
d = sys.argv[1]
class H(http.server.BaseHTTPRequestHandler):
    def answer(self):
        n = int(self.headers.get('Content-Length') or 0)
        body = self.rfile.read(n) if n else b''
        if 'upload' in self.path:
            open(d + '/upload-body', 'wb').write(body)
        with open(d + '/log', 'a') as log:
            log.write('%s %s %s %d\n' % (self.command, self.path, self.headers.get('Authorization', '-'), len(body)))
        lines = open(d + '/script').read().splitlines()
        open(d + '/script', 'w').write(''.join(l + '\n' for l in lines[1:]))
        if lines:
            a = json.loads(lines[0])
        elif self.path.startswith('/maven2/'):
            f = d + '/repo' + self.path
            a = {'code': 200, 'file': f} if os.path.isfile(f) else {'code': 404, 'body': ''}
        else:
            a = {'code': 500, 'body': 'BODY-MARKER: the script ran out'}
        time.sleep(a.get('stall', 0))
        try:
            if 'raw' in a:   # not HTTP at all
                self.wfile.write(a['raw'].encode()); return
            if 'file' in a:
                out = open(a['file'], 'rb').read()
            else:
                out = (a['body'] if isinstance(a['body'], str) else json.dumps(a['body'])).encode()
            self.send_response(a['code'])
            if 'retry' in a: self.send_header('Retry-After', str(a['retry']))
            if 'location' in a: self.send_header('Location', a['location'])
            self.send_header('Content-Length', str(len(out)))
            self.end_headers()
            if self.command != 'HEAD': self.wfile.write(out)
        except OSError: pass
    do_GET = do_POST = do_HEAD = answer
    def log_message(self, *args): pass
s = http.server.ThreadingHTTPServer(('127.0.0.1', 0), H)
s.daemon_threads = True
if len(sys.argv) > 3:
    import ssl
    c = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); c.load_cert_chain(sys.argv[2], sys.argv[3])
    s.socket = c.wrap_socket(s.socket, server_side=True)
open(d + '/port', 'w').write(str(s.server_port))
s.serve_forever()
EOF
: > "$d/script"
python3 -I "$d/server.py" "$d" & server=$!
for _ in $(seq 50); do [ -s "$d/port" ] && break; sleep 0.1; done
base="http://127.0.0.1:$(cat "$d/port")"

# curl, as central.sh runs it: each command line logged, to show no token is on one
mkdir "$d/bin"
printf '#!/bin/sh\nprintf "%%s\\n" "$*" >> "%s/argv"\nexec %s "$@"\n' "$d" "$(command -v curl)" > "$d/bin/curl"
chmod +x "$d/bin/curl"

# central.sh runs itself again with PATH=/usr/bin:/bin; off Actions CENTRAL_TEST_PATH goes before it
export CENTRAL_TEST_PATH="$d/bin" CENTRAL_PORTAL_URL=$base REPO1_URL=$base/maven2 GITHUB_API_URL=$base \
       CENTRAL_BUDGET=10 CENTRAL_BACKOFF=0 CENTRAL_BACKOFF_MAX=1 GITHUB_REPOSITORY=org/repo GITHUB_RUN_ID=77 GITHUB_RUN_ATTEMPT=1
creds=(CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass)
gh=(GH_TOKEN=ghs_SECRETgithubTOKEN)
bearer=$(printf user:secret-pass | base64 -w0)
id=0123abcd-4567-89ef-0123-456789abcdef
# what no line of output may hold: the token, the GitHub token, any body text, a Retry-After's raw value, an injected
# workflow command
secrets=(-e secret-pass -e "$bearer" -e ghs_SECRETgithubTOKEN -e SECRETstateless -e BODY-MARKER -e INJECTED -e 'Wed, 21 Oct')
fail=0 failures=0
bad() { echo "FAILED: $*"; fail=1; failures=$(( failures + 1 )); }

# run <name> <exit> <answer, or - for none> <text in the output> [VAR=value...] -- <args...> [< stdin]
# central.sh runs through its shebang, or with GITHUB_ACTIONS=true as the workflow steps run it, /usr/bin/bash
# central.sh. via (a command to put before central.sh) replaces that: env, to run it through its shebang there too.
via=()
run() {
  local name=$1 want=$2 want_answer=$3 text=$4 got=0 envs=() before=$failures began=$SECONDS; shift 4
  local shell=("${via[@]}")
  while [ "$1" != -- ]; do envs+=("$1"); shift; done; shift
  if (( ${#shell[@]} == 0 )) && [[ " ${envs[*]} " == *" GITHUB_ACTIONS=true "* ]]; then shell=(/usr/bin/bash); fi
  : > "$d/log"; : > "$d/argv"; : > "$d/output"
  out=$(env "${envs[@]}" GITHUB_OUTPUT="$d/output" "${shell[@]}" "$here/central.sh" "$@" 2>&1) || got=$?
  local answers; answers=$(cat "$d/output")
  if [ "$want" = nonzero ]; then [ "$got" != 0 ] || bad "$name: exit 0, wanted can't tell: $out"
  elif [ "$got" != "$want" ]; then bad "$name: exit $got, wanted $want: $out"; fi
  if [ "$want_answer" = - ]; then [ -z "$answers" ] || bad "$name: an answer without exit 0: $answers"
  else
    [ "$answers" = "answer=$want_answer" ] || bad "$name: GITHUB_OUTPUT is '$answers', wanted answer=$want_answer: $out"
    [ "$(tail -1 <<< "$out")" = "answer=$want_answer" ] || bad "$name: stdout's last line isn't the answer: $out"
  fi
  [[ $out == *"$text"* ]] || bad "$name: no '$text' in: $out"
  ! grep -qF "${secrets[@]}" <<< "$out" || bad "$name: a token, a body or a header in the output: $out"
  ! grep -qF -e secret-pass -e "$bearer" -e ghs_SECRET -e SECRETstateless "$d/argv" || bad "$name: a token on curl's command line: $(cat "$d/argv")"
  # the only workflow commands are central.sh's own, at the start of a line
  ! sed -E 's/^::(error|warning|notice):://' <<< "$out" | grep -qF -e '::' -e '##[' \
    || bad "$name: a workflow command in the output: $out"
  [ "$failures" != "$before" ] || echo "ok: $name ($(( SECONDS - began )) s)"
}
pub() { printf '{"code": 200, "body": {"published": %s, "note": "BODY-MARKER"}}\n' "$1"; }
st() { printf '{"code": 200, "body": {"deploymentId": "%s", "deploymentName": "%s", "deploymentState": "%s", "note": "BODY-MARKER"}}\n' "$id" "${2:-fornax4j-1.2.3}" "$1"; }
answers() { printf '%s\n' "$@" > "$d/script"; }
jar() { mkdir -p "$d/repo/maven2/org/example/$1/$2"; printf 'jar %s' "$1" > "$d/repo/maven2/org/example/$1/$2/$1-$2.${3:-jar}"; }
requests() { grep -c "$1" "$d/log" || true; }

# --- exists ------------------------------------------------------------------------------------------------------------
answers "$(pub true)"
run "exists: the Portal says published" 0 yes "the Central Portal says it is published" "${creds[@]}" -- exists org.example thing 1.0
[ "$(cat "$d/log")" = "GET /api/v1/publisher/published?namespace=org.example&name=thing&version=1.0 Bearer $bearer 0" ] || bad "the published request: $(cat "$d/log")"
answers "$(pub false)"
run "exists: the Portal says not published" 0 no "it isn't published" "${creds[@]}" -- exists org.example thing 1.0
jar thing 1.0
answers '{"code": 429, "body": "BODY-MARKER"}' '{"code": 429, "body": "BODY-MARKER", "retry": 999999}'
run "exists: the Portal throttled, repo1 has it" 0 yes "(repo1.maven.org)" "${creds[@]}" CENTRAL_BUDGET=60 -- exists org.example thing 1.0
grep -q "^HEAD /maven2/org/example/thing/1.0/thing-1.0.jar - " "$d/log" || bad "repo1 was asked with the token, or not at all: $(cat "$d/log")"
answers '{"code": 200, "body": "<html>BODY-MARKER</html>"}'
run "exists: an unreadable Portal answer, then a 404" 0 no "a 404 from repo1" "${creds[@]}" -- exists org.example other 1.0
answers '{"code": 200, "body": {"published": "true"}}'
run "exists: published as a string isn't published" 0 no "a 404" "${creds[@]}" -- exists org.example other 1.0
run "exists: no token, repo1 alone" 0 yes "(repo1.maven.org)" -- exists org.example thing 1.0
[ "$(requests /api/)" = 0 ] || bad "the Portal was asked without a token"
answers '{"code": 429, "body": "", "retry": 1}' '{"code": 200, "body": ""}'
run "exists: Retry-After in seconds, honoured" 0 yes "asked to wait 1 s" -- exists org.example thing 1.0
answers '{"code": 503, "body": "", "retry": "Wed, 21 Oct 2026 07:28:00 GMT"}' '{"code": 404, "body": ""}'
run "exists: Retry-After as a date: the backoff, the date never logged" 0 no "backing off" -- exists org.example other 1.0
answers '{"code": 404, "body": "", "retry": 0}' '{"code": 200, "body": ""}'
run "exists: a 404 with Retry-After is a throttle" 0 yes "(repo1.maven.org)" -- exists org.example thing 1.0
answers '{"code": 403, "body": "BODY-MARKER"}' '{"code": 404, "body": ""}'
run "exists: a 403 is a throttle" 0 no "answered 403" -- exists org.example other 1.0
for _ in $(seq 40); do echo '{"code": 429, "body": "BODY-MARKER", "retry": "::error::INJECTED"}'; done > "$d/script"
run "exists: repo1 throttling to the end" 2 - "isn't saying it's not there" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- exists org.example thing 1.0
for _ in $(seq 40); do echo '{"code": 502, "body": "x\n::error::INJECTED\n::set-output name=answer::yes\n##[error]INJECTED"}'; done > "$d/script"
run "exists: 5xx with workflow commands in the body" 2 - "answered 502" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- exists org.example thing 1.0
for _ in $(seq 40); do echo '{"raw": "garbage BODY-MARKER\r\n\r\n"}'; done > "$d/script"
run "exists: garbage instead of HTTP" 2 - "couldn't tell" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- exists org.example thing 1.0
: > "$d/script"
# a stall: the Portal takes the connection and says nothing; the budget holds, request time included
answers '{"code": 200, "body": {"published": true}, "stall": 30}' '{"code": 200, "body": "", "stall": 30}'
start=$SECONDS
run "exists: a stall stays bounded" 2 - "couldn't tell" "${creds[@]}" CENTRAL_BUDGET=4 -- exists org.example thing 1.0
(( SECONDS - start <= 6 )) || bad "a stall held exists for $(( SECONDS - start )) s on a 4 s budget"
: > "$d/script"
run "exists: a budget that isn't a number" 2 - "must be a whole number" CENTRAL_BUDGET=2m -- exists org.example thing 1.0
run "exists: a backoff that isn't a number" 2 - "must be a whole number" CENTRAL_BACKOFF=-1 -- exists org.example thing 1.0
[ ! -s "$d/log" ] || bad "a bad setting still asked"
run "exists: missing arguments" 64 - "usage:" -- exists org.example thing
run "exists: no subcommand" 64 - "usage:" --
run "exists: not a coordinate" 2 - "not a Maven coordinate" -- exists 'org/example' thing 1.0
run "exists: a version that is a path segment" 2 - "not a Maven coordinate" -- exists org.example thing ..
run "exists: a file type it doesn't know" 64 - "usage:" -- exists org.example thing 1.0 war
# the hosts can't be replaced in a release: only off Actions, or in a dry run started by hand
run "exists: another host in a release" 2 - "only in a dry run" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=release -- exists org.example thing 1.0
run "exists: CENTRAL_DRY_RUN in a release" 2 - "CENTRAL_DRY_RUN=true may be set only in a run started by hand" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=release CENTRAL_DRY_RUN=true -- exists org.example thing 1.0
run "exists: CENTRAL_DRY_RUN in a release, the real hosts" 2 - "only in a run started by hand" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=release CENTRAL_DRY_RUN=true CENTRAL_PORTAL_URL= REPO1_URL= GITHUB_API_URL= -- exists org.example thing 1.0
run "exists: another host by hand, not a dry run" 2 - "only in a dry run" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch -- exists org.example thing 1.0
[ ! -s "$d/log" ] || bad "a refused host was still asked"
# ... and on Actions, every host is https, a dry run's too, but http://127.0.0.1 (the harness's fake Portal, a
# stub in the same job) in a dry run started by hand: anything else plain http is refused before any request
port=${base##*:}
for host in "http://localhost:$port" "http://127.0.0.2:$port" "http://127.0.0.1.example.com:$port" "http://0x7f000001:$port" \
            "http://2130706433:$port" "http://0177.0.0.1:$port" "http://127.1:$port" "http://127a0a0a1:$port" \
            "http://127.0.0.1x:$port" "http://127.0.0.1x"; do
  run "exists: an http host in a dry run ($host)" 2 - "must be https" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch CENTRAL_DRY_RUN=true \
      CENTRAL_PORTAL_URL="$host" REPO1_URL="$host/maven2" -- exists org.example thing 1.0
done
for host in "http://127.0.0.1@example.com:$port" "http://127.0.0.1:$port@example.com" "http://[::1]:$port" "http://127.0.0.1:$port?x"; do
  run "exists: not a plain URL in a dry run ($host)" 2 - "isn't a plain http(s) URL" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch CENTRAL_DRY_RUN=true \
      CENTRAL_PORTAL_URL="$host" REPO1_URL="http://127.0.0.1:$port/maven2" -- exists org.example thing 1.0
done
[ ! -s "$d/log" ] || bad "an http host was asked on Actions"
run "exists: http://127.0.0.1 by hand, not a dry run" 2 - "only in a dry run" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch -- exists org.example thing 1.0
[ ! -s "$d/log" ] || bad "http://127.0.0.1 was asked outside a dry run"
answers "$(pub true)"
run "exists: http://127.0.0.1 in a dry run" 0 yes "the Central Portal says it is published" "${creds[@]}" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch CENTRAL_DRY_RUN=true -- exists org.example thing 1.0
[ "$(requests /api/v1/publisher/published)" = 1 ] || bad "the dry run's http://127.0.0.1 wasn't asked: $(cat "$d/log")"
# GITHUB_API_URL as the others (#1126 review): on Actions the runner's https://api.github.com, or a dry run's
run "state-fetch: another GitHub API in a release" 2 - "only in a dry run" "${gh[@]}" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=release CENTRAL_PORTAL_URL= REPO1_URL= -- state-fetch 1.2.3 "$d/state"
run "state-fetch: another GitHub API by hand, not a dry run" 2 - "only in a dry run" "${gh[@]}" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch CENTRAL_PORTAL_URL= REPO1_URL= -- state-fetch 1.2.3 "$d/state"
[ ! -s "$d/log" ] || bad "another GitHub API was asked in a release"
# an https host in a dry run passes the gate (and, nothing listening there, can't tell)
run "exists: an https host in a dry run" 2 - "isn't saying it's not there" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch CENTRAL_DRY_RUN=true \
    CENTRAL_PORTAL_URL=https://127.0.0.1:1 REPO1_URL=https://127.0.0.1:1/maven2 GITHUB_API_URL=https://127.0.0.1:1 CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- exists org.example thing 1.0
run "exists: a host that isn't a URL" 2 - "plain http(s) URL" REPO1_URL='http://x/$(id)' -- exists org.example thing 1.0
# a crash: mktemp dies (central.sh stops where it was), or base64 dies making the token's config
mkdir "$d/crash"; printf '#!/bin/sh\nkill -SEGV $$\n' > "$d/crash/mktemp"; chmod +x "$d/crash/mktemp"
run "exists: a crash" nonzero - "stopped at line" CENTRAL_TEST_PATH="$d/crash:$d/bin" -- exists org.example thing 1.0
rm "$d/crash/mktemp"; printf '#!/bin/sh\nkill -SEGV $$\n' > "$d/crash/base64"; chmod +x "$d/crash/base64"
run "exists: base64 crashing on the token" 2 - "curl config couldn't be made" "${creds[@]}" CENTRAL_TEST_PATH="$d/crash:$d/bin" -- exists org.example thing 1.0
[ ! -s "$d/log" ] || bad "asked after a crash: $(cat "$d/log")"
# a kill, in the middle of a stalled request: no answer, at once
for sig in TERM KILL; do
  answers '{"code": 200, "body": {"published": true}, "stall": 30}'
  : > "$d/output"
  env "${creds[@]}" GITHUB_OUTPUT="$d/output" "$here/central.sh" exists org.example thing 1.0 > "$d/killed" 2>&1 & pid=$!
  sleep 1; start=$SECONDS; kill -s "$sig" "$pid"; rc=0; wait "$pid" 2> /dev/null || rc=$?
  { [ "$rc" != 0 ] && [ ! -s "$d/output" ] && (( SECONDS - start <= 2 )); } && echo "ok: exists: killed ($sig)" \
    || bad "killed with $sig: exit $rc, output '$(cat "$d/output")', $(( SECONDS - start )) s: $(cat "$d/killed")"
done
sleep 0.5; : > "$d/script"

# --- published (the Portal alone, several artifacts) ---------------------------------------------------------------------
answers "$(pub true)" "$(pub true)"
run "published: all" 0 yes "2 of 2" "${creds[@]}" -- published org.example 1.0 a b
answers "$(pub false)" "$(pub false)"
run "published: none" 0 no "0 of 2" "${creds[@]}" -- published org.example 1.0 a b
answers "$(pub true)" "$(pub false)"
run "published: some" 0 mixed "1 of 2" "${creds[@]}" -- published org.example 1.0 a b
answers "$(pub true)" '{"code": 401, "body": "BODY-MARKER"}'
run "published: one it can't tell" 2 - "answered 401" "${creds[@]}" -- published org.example 1.0 a b
run "published: no token" 2 - "must be set" -- published org.example 1.0 a b

# --- fetch ---------------------------------------------------------------------------------------------------------------
run "fetch: there" 0 fetched "Downloaded" -- fetch org.example thing 1.0 "$d/got.jar"
[ "$(cat "$d/got.jar")" = "jar thing" ] || bad "fetch wrote $(cat "$d/got.jar" 2> /dev/null)"
run "fetch: a 404" 0 absent "a 404" -- fetch org.example other 1.0 "$d/none.jar"
[ ! -e "$d/none.jar" ] || bad "fetch wrote a file for a 404"
for _ in $(seq 40); do echo '{"code": 429, "body": "BODY-MARKER"}'; done > "$d/script"
run "fetch: throttled to the end" 2 - "last answered 429" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- fetch org.example thing 1.0 "$d/t.jar"
: > "$d/script"

# --- state-fetch: what any run kept of this version's upload ---------------------------------------------------------------
listing() {   # listing <name> [<artifact id> <expired>]...
  local name=$1 items=() ; shift
  while (( $# )); do items+=("{\"id\": $1, \"name\": \"$name\", \"expired\": $2}"); shift 2; done
  local IFS=,; printf '{"code": 200, "body": {"total_count": %d, "artifacts": [%s]}}\n' "${#items[@]}" "${items[*]}"
}
zipped() {   # zipped <file name> <content>: a zip as GitHub gives an artifact
  rm -rf "$d/z"; mkdir "$d/z"; printf '%s\n' "$2" > "$d/z/$1"; (cd "$d/z" && zip -q "$d/$1.zip" "$1")
  printf '{"code": 200, "file": "%s"}\n' "$d/$1.zip"
}
rm -rf "$d/state"
answers "$(listing central-deployment-1.2.3)" "$(listing central-deployment-1.2.3-id)"
run "state-fetch: none, GitHub says so" 0 none "No run of org/repo kept" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
[ -z "$(ls -A "$d/state")" ] || bad "state-fetch wrote into the state dir: $(ls "$d/state")"
grep -q '^GET /repos/org/repo/actions/artifacts?name=central-deployment-1.2.3&per_page=100 Bearer ghs_SECRETgithubTOKEN ' "$d/log" || bad "the listing: $(cat "$d/log")"
# GitHub's stateless installation token (#1247): ghs_<app id>_<a JWT>, some 520 characters, dots and underscores in it
stateless="ghs_123456_eyJ$(printf 'SECRETstateless%.0s' {1..10})J9.eyJ$(printf 'stateless_SECRET-%.0s' {1..14})fQ.$(printf 'sig%.0s' {1..43})"
rm -rf "$d/state"
answers "$(listing central-deployment-1.2.3)" "$(listing central-deployment-1.2.3-id)"
run "state-fetch: GitHub's stateless token (${#stateless} characters)" 0 none "No run of org/repo kept" GH_TOKEN="$stateless" \
  -- state-fetch 1.2.3 "$d/state"
grep -qF "Bearer $stateless " "$d/log" || bad "the stateless token didn't reach GitHub whole: $(cut -c1-200 "$d/log")"
answers "$(listing central-deployment-1.2.3 5 true)" "$(listing central-deployment-1.2.3-id)"
run "state-fetch: an expired artifact is none" 0 none "No run" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
# a fork's pull request (no Portal token there) can keep an artifact of any name: left out; one from this repository isn't
answers '{"code": 200, "body": {"total_count": 1, "artifacts": [{"id": 5, "name": "central-deployment-1.2.3-id", "expired": false, "workflow_run": {"id": 9, "repository_id": 1, "head_repository_id": 2}}]}}' \
    '{"code": 200, "body": {"total_count": 1, "artifacts": [{"id": 5, "name": "central-deployment-1.2.3-id", "expired": false, "workflow_run": {"id": 9, "repository_id": 1, "head_repository_id": 2}}]}}'
run "state-fetch: a fork's artifact is left out" 0 none "No run" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers '{"code": 200, "body": {"total_count": 1, "artifacts": [{"id": 5, "name": "central-deployment-1.2.3", "expired": false, "workflow_run": {"id": 9, "repository_id": 1, "head_repository_id": 1}}]}}' "$(zipped intent 'run=70 attempt=2')" "$(listing central-deployment-1.2.3-id)"
run "state-fetch: this repository's artifact counts" 0 found "Found central-deployment-1.2.3 " "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
rm -rf "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipped intent 'run=70 attempt=2')" "$(listing central-deployment-1.2.3-id 6 false)" "$(zipped id "$id")"
run "state-fetch: the intent and the id" 0 found "Found central-deployment-1.2.3-id" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
[ "$(cat "$d/state/intent")" = "run=70 attempt=2" ] && [ "$(cat "$d/state/id")" = "$id" ] || bad "state-fetch's state: $(cat "$d/state"/*)"
grep -q '^GET /repos/org/repo/actions/artifacts/6/zip ' "$d/log" || bad "the download: $(cat "$d/log")"
rm -rf "$d/state"
for _ in $(seq 40); do echo '{"code": 500, "body": "BODY-MARKER"}'; done > "$d/script"
run "state-fetch: a listing that fails is can't tell" 2 - "didn't list" "${gh[@]}" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" '{"code": 404, "body": "BODY-MARKER"}'
run "state-fetch: a download that fails is can't tell" 2 - "didn't give" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers '{"code": 200, "body": {"total_count": 1, "artifacts": [{"id": "5", "name": "central-deployment-1.2.3", "expired": false}]}}'
run "state-fetch: a listing it can't read" 2 - "didn't list" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers '{"code": 200, "body": {"total_count": 150, "artifacts": []}}'
run "state-fetch: more than a page" 2 - "didn't list" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3 5 false 7 false)"
run "state-fetch: two intents" 2 - "2 artifacts are named" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
# a release from before #1126 kept its deployment id under the intent marker's name (#1251): a kept upload with that id
rm -rf "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipped id "$id")" "$(listing central-deployment-1.2.3-id)"
run "state-fetch: a pre-#1126 id under the intent's name" 0 found "Found central-deployment-1.2.3 " "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
[[ $(cat "$d/state/id" 2> /dev/null) == "$id" && ! -e $d/state/intent ]] || bad "the pre-#1126 id: $(ls "$d/state")"
run "prepare: a pre-#1126 id is an earlier deployment" 0 deployment "An earlier attempt uploaded deployment $id" "${creds[@]}" \
  -- prepare 1.2.3 "$d/state"
rm -rf "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipped id "$id")" "$(listing central-deployment-1.2.3-id 6 false)" "$(zipped id "$id")"
run "state-fetch: a pre-#1126 id and an -id artifact" 2 - "Two artifacts of Fornax4j 1.2.3 name a deployment id" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipped deployment "$id")"
run "state-fetch: an intent artifact holding something else" 2 - "something other than its intent file" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipped id 'BODY-MARKER')"
run "state-fetch: a pre-#1126 id artifact without an id" 2 - "doesn't hold a deployment id" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3)" "$(listing central-deployment-1.2.3-id 6 false)" "$(zipped id 'BODY-MARKER')"
run "state-fetch: an id artifact without an id" 2 - "doesn't hold a deployment id" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
run "state-fetch: no GitHub token" 2 - "GH_TOKEN must be set" -- state-fetch 1.2.3 "$d/state"
run "state-fetch: a GitHub token over 4096 characters" 2 - "GH_TOKEN must be set" GH_TOKEN="ghs_$(printf 'a%.0s' {1..4093})" \
  -- state-fetch 1.2.3 "$d/state"
run "state-fetch: a GitHub token of a character it can't carry" 2 - "GH_TOKEN must be set" GH_TOKEN='ghs_a"b' \
  -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" '{"code": 200, "body": "BODY-MARKER"}'
run "state-fetch: an artifact that isn't a zip" 2 - "isn't a zip" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipped intent 'run=70 attempt=2 BODY-MARKER')"
run "state-fetch: an intent artifact that isn't a marker" 2 - "isn't an intent marker" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
[ ! -e "$d/state/intent" ] || bad "state-fetch kept a garbled intent"
: > "$d/script"
# A fake-Portal dry run's artifacts are dryrun-<run id>-central-deployment-<version>[-id] (the harness's): its state-fetch
# asks for those names alone, and a release's for the plain ones alone, whatever a listing holds (the stand-in here
# lists every name it is given, so GitHub's own filter by name is no part of the test)
both() {   # both <artifact id> <expired> <name>...: a listing of each name, all with that id
  local aid=$1 exp=$2 items=() n; shift 2
  for n in "$@"; do items+=("{\"id\": $aid, \"name\": \"$n\", \"expired\": $exp}"); done
  local IFS=,; printf '{"code": 200, "body": {"total_count": %d, "artifacts": [%s]}}\n' "${#items[@]}" "${items[*]}"
}
rm -rf "$d/state"
answers "$(both 5 false central-deployment-1.2.3)" "$(both 6 false central-deployment-1.2.3-id)"
run "state-fetch: a dry run never sees a release's marker" 0 none "No run of org/repo kept" "${gh[@]}" CENTRAL_DRY_RUN=true -- state-fetch 1.2.3 "$d/state"
grep -q '^GET /repos/org/repo/actions/artifacts?name=dryrun-77-central-deployment-1.2.3&per_page=100 ' "$d/log" \
  && grep -q '^GET /repos/org/repo/actions/artifacts?name=dryrun-77-central-deployment-1.2.3-id&per_page=100 ' "$d/log" \
  || bad "a dry run's state-fetch asked for other names: $(cat "$d/log")"
[ -z "$(ls -A "$d/state")" ] || bad "a dry run's state-fetch kept a release's marker: $(ls "$d/state")"
answers "$(both 5 false dryrun-77-central-deployment-1.2.3 dryrun-78-central-deployment-1.2.3)" "$(both 6 false dryrun-77-central-deployment-1.2.3-id)"
run "state-fetch: a release never sees a dry run's marker" 0 none "No run of org/repo kept" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
grep -q '^GET /repos/org/repo/actions/artifacts?name=central-deployment-1.2.3&per_page=100 ' "$d/log" || bad "a release's state-fetch: $(cat "$d/log")"
[ -z "$(ls -A "$d/state")" ] || bad "a release's state-fetch kept a dry run's marker: $(ls "$d/state")"
answers "$(both 5 false central-deployment-1.2.3 dryrun-78-central-deployment-1.2.3 dryrun-77-central-deployment-1.2.3)" \
    "$(zipped intent 'run=77 attempt=1')" "$(both 6 false central-deployment-1.2.3-id)"
run "state-fetch: a dry run finds its own run's marker alone" 0 found "Found dryrun-77-central-deployment-1.2.3 " "${gh[@]}" CENTRAL_DRY_RUN=true -- state-fetch 1.2.3 "$d/state"
[ "$(cat "$d/state/intent")" = "run=77 attempt=1" ] && [ ! -e "$d/state/id" ] || bad "a dry run's state: $(ls "$d/state")"
fresh_state() { rm -rf "$d/state"; mkdir "$d/state"; }
fresh_state; printf 'run=77 attempt=1\n' > "$d/state/intent"; printf 'run=77 attempt=1\n' > "$d/state/posted"
answers "$(pub false)"
run "prepare: a dry run's intent stop names its artifact" 2 - "Delete the artifact dryrun-77-central-deployment-1.2.3 " "${creds[@]}" CENTRAL_DRY_RUN=true GITHUB_RUN_ATTEMPT=2 -- prepare 1.2.3 "$d/state"
fresh_state; printf 'run=77 attempt=1\n' > "$d/state/intent"; printf 'PK bundle' > "$d/dry-bundle.zip"
# a dry run uploads to http://127.0.0.1[:<port>] alone: the real Portal however spelt, and any other host, are refused
for host in "" https://central.sonatype.com https://Central.Sonatype.com https://central.sonatype.com:443 \
            https://central.sonatype.com. https://example.com "http://localhost:${base##*:}" "http://127.0.0.1:${base##*:}/api"; do
  run "publish: a dry run uploads to the stub alone (${host:-the real Portal})" 2 - "uploads to a fake Portal on http://127.0.0.1" "${creds[@]}" \
      CENTRAL_DRY_RUN=true CENTRAL_PORTAL_URL="$host" -- publish "$d/dry-bundle.zip" 1.2.3 "$d/state"
  [ ! -e "$d/state/posted" ] && [ ! -s "$d/argv" ] || bad "a dry run's upload went towards ${host:-the real Portal}: $(cat "$d/argv")"
done
run "state-fetch: a dry run without a run id" 2 - "GITHUB_RUN_ID must be set in a dry run" "${gh[@]}" CENTRAL_DRY_RUN=true GITHUB_RUN_ID= -- state-fetch 1.2.3 "$d/state"
rm -rf "$d/state"
: > "$d/script"

# versions go into URLs and artifact names: anything but a version is refused before a request
for bad_v in '1.2.3/../x' '1.2.3&name=x' '1.2.3?x' '1.2.3 x' ''; do
  run "state-fetch: not a version ('$bad_v')" 2 - "not a version" "${gh[@]}" -- state-fetch "$bad_v" "$d/state"
  run "prepare: not a version ('$bad_v')" 2 - "not a version" "${creds[@]}" -- prepare "$bad_v" "$d/state"
done
[ ! -s "$d/log" ] || bad "asked about a version that isn't one: $(cat "$d/log")"

# --- prepare and publish: one upload, ever ---------------------------------------------------------------------------------
printf 'PK bundle' > "$d/bundle.zip"
fresh() { rm -rf "$d/state"; mkdir "$d/state"; }
uploads() { requests '^POST /api/v1/publisher/upload'; }
# attempt 1: not published, no intent: absent, the marker written; then the upload, validated
fresh; answers "$(pub false)"
run "prepare: not published, nothing kept: absent" 0 absent "this attempt uploads it" "${creds[@]}" -- prepare 1.2.3 "$d/state"
[ "$(cat "$d/state/intent")" = "run=77 attempt=1" ] || bad "the intent marker: $(cat "$d/state/intent")"
answers '{"code": 201, "body": "'"$id"'"}' "$(st VALIDATING)" "$(st PUBLISHING)"
run "publish: uploaded, then validated" 0 publishing "deployment $id" "${creds[@]}" CENTRAL_POLL=0 -- publish "$d/bundle.zip" 1.2.3 "$d/state"
grep -q "^POST /api/v1/publisher/upload?name=fornax4j-1.2.3&publishingType=AUTOMATIC Bearer $bearer " "$d/log" || bad "the upload request: $(cat "$d/log")"
grep -q 'name="bundle"; filename="bundle.zip"' "$d/upload-body" && grep -q 'Content-Type: application/octet-stream' "$d/upload-body" \
  && grep -q 'PK bundle' "$d/upload-body" || bad "the upload's form: $(cat "$d/upload-body")"
[ "$(cat "$d/state/id")" = "$id" ] || bad "the id wasn't kept"
# published already
fresh; answers "$(pub true)"
run "prepare: published already" 0 published "already published" "${creds[@]}" -- prepare 1.2.3 "$d/state"
[ ! -e "$d/state/intent" ] || bad "an intent marker for a version Central has"
# the Portal can't tell: never absent, no marker
fresh; for _ in $(seq 40); do echo '{"code": 503, "body": "BODY-MARKER"}'; done > "$d/script"
run "prepare: the Portal can't tell" 2 - "nothing was uploaded" "${creds[@]}" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- prepare 1.2.3 "$d/state"
[ ! -e "$d/state/intent" ] || bad "an intent marker when the Portal couldn't tell"
answers '{"code": 200, "body": {"published": null}}'
run "prepare: published null" 2 - "nothing was uploaded" "${creds[@]}" -- prepare 1.2.3 "$d/state"
[ ! -e "$d/state/intent" ] || bad "an intent marker for published null"
: > "$d/script"

# a 502 on the upload: can't tell, the marker stays; the re-run (attempt 2, the marker from the artifact) uploads nothing
fresh; answers "$(pub false)"
run "prepare: attempt 1" 0 absent "uploads it" "${creds[@]}" -- prepare 1.2.3 "$d/state"
answers '{"code": 502, "body": "BODY-MARKER\n::error::INJECTED"}'
run "publish: a 502 on the upload" 2 - "may or may not have taken" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 1 ] || bad "the 502 was uploaded again: $(uploads) uploads"
[ -e "$d/state/intent" ] && [ ! -e "$d/state/id" ] || bad "after the 502: $(ls "$d/state")"
answers "$(pub false)"
run "prepare: the re-run after a 502" 2 - "Deployments, find the deployments named fornax4j-1.2.3" "${creds[@]}" GITHUB_RUN_ATTEMPT=2 -- prepare 1.2.3 "$d/state"
run "publish: the re-run after a 502, called anyway" 2 - "may or may not have uploaded" "${creds[@]}" GITHUB_RUN_ATTEMPT=2 -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 0 ] || bad "a re-run uploaded again"
# the marker with no id, re-run after a person looked: still stops until the Portal says published, then goes on
answers "$(pub false)"
run "prepare: an intent without an id, again" 2 - "None at all: no upload happened. Delete the artifact central-deployment-1.2.3" "${creds[@]}" GITHUB_RUN_ID=78 -- prepare 1.2.3 "$d/state"
[[ $out == *"::error::"* ]] || bad "the intent stop isn't an error: $out"
answers "$(pub true)"
run "prepare: an intent without an id, once published" 0 published "already published" "${creds[@]}" GITHUB_RUN_ATTEMPT=3 -- prepare 1.2.3 "$d/state"
# a stalled upload: bounded, can't tell, the marker stays
fresh; answers "$(pub false)"
run "prepare: before a stalled upload" 0 absent "uploads it" "${creds[@]}" -- prepare 1.2.3 "$d/state"
answers '{"code": 201, "body": "'"$id"'", "stall": 30}'
start=$SECONDS
run "publish: a stalled upload" 2 - "may or may not have taken" "${creds[@]}" CENTRAL_BUDGET=3 -- publish "$d/bundle.zip" 1.2.3 "$d/state"
(( SECONDS - start <= 5 )) || bad "a stalled upload held publish for $(( SECONDS - start )) s"
[ "$(uploads)" = 1 ] || bad "a stalled upload: $(uploads) POSTs, not 1"
[ -e "$d/state/intent" ] && [ -e "$d/state/posted" ] && [ ! -e "$d/state/id" ] || bad "after the stalled upload: $(ls "$d/state")"
run "publish: again in the same attempt after the stall" 2 - "may or may not have uploaded" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 0 ] || bad "the same attempt uploaded again after a stall: $(uploads)"
# an answer to the upload that isn't an id
fresh; printf 'run=77 attempt=1\n' > "$d/state/intent"
answers '{"code": 201, "body": "<html>BODY-MARKER</html>"}'
run "publish: an upload answer that isn't an id" 2 - "may or may not have taken" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
# a 429 on the upload: the bundle is POSTed once and never again, on any answer (#1126 review: it was POSTed twice)
fresh; printf 'run=77 attempt=1\n' > "$d/state/intent"
answers '{"code": 429, "body": "", "retry": 0}' '{"code": 201, "body": "'"$id"'"}' "$(st PUBLISHED)"
run "publish: a 429 on the upload is can't tell, sent once" 2 - "It is not sent again" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 1 ] || bad "a throttled upload: $(uploads) POSTs, not 1"
[[ $out == *"Deployments, find the deployments named fornax4j-1.2.3"* ]] || bad "a 429 on the upload without the intent guidance: $out"
[ -e "$d/state/intent" ] && [ -e "$d/state/posted" ] && [ ! -e "$d/state/id" ] || bad "after the 429: $(ls "$d/state")"
# the same attempt's publish again (the marker is this attempt's): posted says it was sent, so nothing is
run "publish: again in the same attempt after the 429" 2 - "may or may not have uploaded" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 0 ] || bad "the same attempt uploaded again: $(uploads)"
answers "$(pub false)"
run "prepare: again in the same attempt after the 429" 2 - "may or may not have uploaded" "${creds[@]}" -- prepare 1.2.3 "$d/state"
# a 4xx is no proof the Portal took nothing: can't tell, as a 5xx, never "refused, re-run"
for code in 400 401 403; do
  fresh; printf 'run=77 attempt=1\n' > "$d/state/intent"
  answers '{"code": '"$code"', "body": "BODY-MARKER"}'
  run "publish: a $code on the upload is can't tell" 2 - "answered $code (curl 0) to the upload" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
  [[ $out != *"delete the artifact central-deployment-1.2.3 (Actions, the run, Artifacts), then re-run"* ]] || bad "a $code told to delete and re-run: $out"
  [ "$(uploads)" = 1 ] || bad "a $code: $(uploads) POSTs"
done
# published:false while a deployment is in flight: the id decides, no probe, no upload
fresh; printf 'run=70 attempt=1\n' > "$d/state/intent"; echo "$id" > "$d/state/id"
answers "$(pub false)"
run "prepare: published:false, a deployment in flight" 0 deployment "not asking" "${creds[@]}" -- prepare 1.2.3 "$d/state"
[ ! -s "$d/log" ] || bad "prepare asked with an id: $(cat "$d/log")"
: > "$d/script"
answers "$(st VALIDATING)" "$(st PUBLISHING)"
run "publish: waits on the deployment in flight" 0 publishing "not uploading again" "${creds[@]}" CENTRAL_POLL=0 -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 0 ] && [ "$(requests "^POST /api/v1/publisher/status?id=$id Bearer $bearer ")" = 2 ] || bad "the wait on the deployment: $(cat "$d/log")"
answers "$(st PUBLISHED fornax4j-1.2.2)"
run "publish: an id of another version's deployment" 2 - "no state for deployment $id of fornax4j-1.2.3" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 0 ] || bad "uploaded beside another version's deployment"
answers "$(st FAILED)"
run "publish: the deployment FAILED" 0 failed "failed deployment $id" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
answers '{"code": 404, "body": "BODY-MARKER"}'
run "publish: a deployment the Portal doesn't know" 2 - "no state for deployment" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
answers '{"code": 200, "body": {"deploymentState": "published\n::error::INJECTED"}}'
run "publish: a state it can't read" 2 - "no state for deployment" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
for _ in $(seq 20); do st VALIDATING; done > "$d/script"
run "publish: still VALIDATING past the budget" 2 - "still VALIDATING" "${creds[@]}" CENTRAL_BUDGET=2 CENTRAL_POLL=1 -- publish "$d/bundle.zip" 1.2.3 "$d/state"
: > "$d/script"
echo 'not an id' > "$d/state/id"
run "prepare: a garbled id" 2 - "doesn't hold a deployment id" "${creds[@]}" -- prepare 1.2.3 "$d/state"
# publish without prepare's absent in this attempt: never an upload
fresh
run "publish: no intent marker" 2 - "only after prepare answered absent" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
printf 'run=77 attempt=1\n' > "$d/state/intent"
run "publish: no run id" 2 - "GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT must be set" "${creds[@]}" GITHUB_RUN_ID= -- publish "$d/bundle.zip" 1.2.3 "$d/state"
run "publish: no token" 2 - "must be set" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
run "publish: no bundle" 2 - "no bundle" "${creds[@]}" -- publish "$d/none.zip" 1.2.3 "$d/state"
run "publish: missing arguments" 64 - "usage:" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3
[ "$(uploads)" = 0 ] || bad "an upload without its preconditions"
# the missing artifact on attempt 2: GitHub lists none, so no attempt reached the intent step (its artifact is kept
# before any upload), and attempt 2 is a first upload
fresh
answers "$(listing central-deployment-1.2.3)" "$(listing central-deployment-1.2.3-id)"
run "state-fetch: attempt 2, no artifact" 0 none "No run" "${gh[@]}" GITHUB_RUN_ATTEMPT=2 -- state-fetch 1.2.3 "$d/state"
answers "$(pub false)"
run "prepare: attempt 2, no artifact" 0 absent "uploads it" "${creds[@]}" GITHUB_RUN_ATTEMPT=2 -- prepare 1.2.3 "$d/state"
answers '{"code": 201, "body": "'"$id"'"}' "$(st PUBLISHED)"
run "publish: attempt 2's upload" 0 published "Uploaded" "${creds[@]}" GITHUB_RUN_ATTEMPT=2 -- publish "$d/bundle.zip" 1.2.3 "$d/state"

# --- await-served ------------------------------------------------------------------------------------------------------------
jar a 2.0; jar a 2.0 pom; jar b 2.0
coords=$'org.example a 2.0 pom\norg.example a 2.0\n\norg.example b 2.0 jar'
run "await-served: all there" 0 served "All 3 files" -- await-served <<< "$coords"
rm "$d/repo/maven2/org/example/b/2.0/b-2.0.jar"
( sleep 2; jar b 2.0 ) & later=$!
run "await-served: one appears" 0 served "isn't served yet" CENTRAL_POLL=1 -- await-served <<< "$coords"
wait "$later"
rm "$d/repo/maven2/org/example/b/2.0/b-2.0.jar"
run "await-served: a 404 to the end" 0 missing "isn't on repo1.maven.org (a 404)" CENTRAL_BUDGET=3 CENTRAL_POLL=1 -- await-served <<< "$coords"
for _ in $(seq 40); do echo '{"code": 429, "body": "BODY-MARKER"}'; done > "$d/script"
run "await-served: throttled to the end" 2 - "last answered 429" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- await-served <<< "$coords"
: > "$d/script"
run "await-served: a bad line" 2 - "not <group> <artifact> <version>" -- await-served <<< 'org.example a 2.0 war'
run "await-served: nothing on stdin" 2 - "no files on stdin" -- await-served < /dev/null
# text from outside that does reach the log, neutralised: no workflow command, no control characters
run "await-served: a line with workflow commands in it" 2 - "not <group> <artifact> <version>" -- await-served <<< $'org.example a 2.0 jar ::error::x\r##[error]y'
[[ $out != *$'\r'* ]] || bad "a carriage return reached the log"

# --- the clean re-exec (#1126 review): what the environment brings in is gone before anything is asked ---------------
# a proxy: the request goes straight to the host, never by way of the proxy (which would see an absolute URL)
answers "$(pub true)"
run "env: a proxy is no route" 0 yes "the Central Portal says it is published" "${creds[@]}" http_proxy="$base" HTTP_PROXY="$base" \
    HTTPS_PROXY="$base" ALL_PROXY="$base" all_proxy="$base" NO_PROXY=none CURL_CA_BUNDLE=/nonexistent SSL_CERT_FILE=/nonexistent \
    SSL_CERT_DIR=/nonexistent SSLKEYLOGFILE="$d/keylog" -- exists org.example thing 1.0
! grep -q ' http://' "$d/log" || bad "a request went by way of the proxy: $(cat "$d/log")"
[ ! -e "$d/keylog" ] || bad "SSLKEYLOGFILE was honoured"
# an exported function in place of jq, saying published to anything: dropped
answers "$(pub false)"
run "env: an exported jq function" 0 no "it isn't published" "${creds[@]}" 'BASH_FUNC_jq%%=() { echo true; }' -- exists org.example thing 1.0
# BASHOPTS=nocasematch: a state "published" would match PUBLISHED and [A-Z_]; with it gone, it is no state
fresh; echo "$id" > "$d/state/id"
answers '{"code": 200, "body": {"deploymentName": "fornax4j-1.2.3", "deploymentState": "published"}}'
run "env: BASHOPTS=nocasematch" 2 - "no state for deployment" "${creds[@]}" BASHOPTS=nocasematch SHELLOPTS=braceexpand:hashall:interactive-comments:noglob -- publish "$d/bundle.zip" 1.2.3 "$d/state"
# BASH_ENV, run before central.sh's first line: what it defines is gone in the shell that runs the checks
printf 'jq() { echo true; }\nshopt -s nocasematch\nIFS=x\n' > "$d/bash-env"
answers "$(pub false)"
run "env: BASH_ENV" 0 no "it isn't published" "${creds[@]}" BASH_ENV="$d/bash-env" ENV="$d/bash-env" -- exists org.example thing 1.0
# TMPDIR: not where the temp dir goes (RUNNER_TEMP, checked, or /tmp)
answers "$(pub true)"
run "env: TMPDIR" 0 yes "published" "${creds[@]}" TMPDIR=/nonexistent IFS=x -- exists org.example thing 1.0
mkdir "$d/runner-temp"; answers "$(pub true)"
run "env: RUNNER_TEMP" 0 yes "published" "${creds[@]}" RUNNER_TEMP="$d/runner-temp" -- exists org.example thing 1.0
[ -z "$(ls -A "$d/runner-temp")" ] || bad "the temp dir was left in RUNNER_TEMP: $(ls "$d/runner-temp")"
run "env: a RUNNER_TEMP that isn't a directory" 2 - "RUNNER_TEMP isn't a directory" RUNNER_TEMP="$d/none" -- exists org.example thing 1.0
# CENTRAL_TEST_PATH is a test's alone: on Actions, PATH is /usr/bin:/bin whatever is set (no curl that logs its argv)
: > "$d/argv"; answers "$(pub true)"
env "${creds[@]}" GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch CENTRAL_DRY_RUN=true CENTRAL_PORTAL_URL=https://127.0.0.1:1 \
    REPO1_URL=https://127.0.0.1:1/maven2 GITHUB_API_URL=https://127.0.0.1:1 CENTRAL_BUDGET=1 \
    /usr/bin/bash "$here/central.sh" exists org.example thing 1.0 > /dev/null 2>&1 || true
[ ! -s "$d/argv" ] && echo "ok: CENTRAL_TEST_PATH ignored on Actions" || bad "CENTRAL_TEST_PATH was used on Actions"
: > "$d/script"

# --- bounded reads and waits ---------------------------------------------------------------------------------------------
# a Retry-After of 0 (or CENTRAL_BACKOFF=0) waits 1 s, never spins
answers '{"code": 429, "body": "", "retry": 0}' '{"code": 200, "body": ""}'
run "bounds: a Retry-After of 0 waits 1 s" 0 yes "asked to wait 1 s" CENTRAL_BACKOFF=0 -- exists org.example thing 1.0
for _ in $(seq 40); do echo '{"code": 429, "body": ""}'; done > "$d/script"
run "bounds: a backoff of 0 waits 1 s" 2 - "backing off 1 s" CENTRAL_BUDGET=3 CENTRAL_BACKOFF=0 CENTRAL_BACKOFF_MAX=0 -- exists org.example thing 1.0
(( $(requests /maven2/) <= 4 )) || bad "a backoff of 0 spun: $(requests /maven2/) requests in 3 s"
: > "$d/script"
# a GET of a jar is capped (natives jars are about 100 MB at most; 400 MiB is 4x)
run "bounds: fetch caps the size" 0 fetched "Downloaded" -- fetch org.example thing 1.0 "$d/got.jar"
grep -q -- '--max-filesize 419430400' "$d/argv" || bad "fetch's GET has no size cap: $(cat "$d/argv")"
# stdin that never ends: await-served gives up at the deadline, not never
mkfifo "$d/fifo"; exec 8<> "$d/fifo"; start=$SECONDS
run "bounds: stdin that stays open" 2 - "stdin wasn't read within" CENTRAL_BUDGET=2 -- await-served < "$d/fifo"
exec 8>&-
(( SECONDS - start <= 4 )) || bad "an open stdin held await-served for $(( SECONDS - start )) s"
head -c 3000 /dev/zero | tr '\0' a > "$d/long"
run "bounds: a line over 1000 characters" 2 - "over 1000 characters" -- await-served < "$d/long"
# a NUL in a kept file: refused, and bash never says "ignored null byte"
fresh; printf '0123abcd\0-4567-89ef' > "$d/state/id"
run "bounds: a NUL in the id file" 2 - "doesn't hold a deployment id" "${creds[@]}" -- prepare 1.2.3 "$d/state"
[[ $out != *"null byte"* ]] || bad "bash warned of a null byte: $out"
fresh; printf 'run=77\0 attempt=1\n' > "$d/state/intent"
run "bounds: a NUL in the intent file" 2 - "may or may not have uploaded" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[[ $out != *"null byte"* ]] || bad "bash warned of a null byte: $out"
fresh; head -c 5000 /dev/zero | tr '\0' 0 > "$d/state/id"
run "bounds: an id file over 4 KiB" 2 - "doesn't hold a deployment id" "${creds[@]}" -- prepare 1.2.3 "$d/state"
# artifacts' zips: one regular entry of at most 4 KiB, looked into before anything comes out of it
zipof() {   # zipof <name> [-y] <files...>: a zip made in $d/z of those files (-y: links as links), as an answer
  local name=$1 opts=(-q); shift
  if [ "$1" = -y ]; then opts+=(-y); shift; fi
  rm -f "$d/$name.zip"; (cd "$d/z" && zip "${opts[@]}" "$d/$name.zip" "$@")
  printf '{"code": 200, "file": "%s"}\n' "$d/$name.zip"
}
rm -rf "$d/z"; mkdir "$d/z"; printf 'run=70 attempt=2\n' > "$d/z/intent"; printf 'x' > "$d/z/other"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipof two intent other)"
run "bounds: an artifact of two files" 2 - "something other than its intent file" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
rm -rf "$d/z"; mkdir "$d/z"; printf 'run=70 attempt=2\n' > "$d/z/real"; ln -s real "$d/z/intent"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipof link -y intent)"
run "bounds: an artifact whose file is a link" 2 - "a regular file of at most 4 KiB" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
rm -rf "$d/z"; mkdir "$d/z"; { printf 'run=70 attempt=2\n'; head -c 100000 /dev/zero | tr '\0' ' '; } > "$d/z/intent"
answers "$(listing central-deployment-1.2.3 5 false)" "$(zipof big intent)"
run "bounds: an artifact over 4 KiB" 2 - "a regular file of at most 4 KiB" "${gh[@]}" -- state-fetch 1.2.3 "$d/state"
: > "$d/script"
# the intent file in the state dir is capped as the id file is
fresh; { printf 'run=77 attempt=1\n'; head -c 5000 /dev/zero | tr '\0' ' '; } > "$d/state/intent"
run "bounds: an intent file over 4 KiB" 2 - "may or may not have uploaded" "${creds[@]}" -- publish "$d/bundle.zip" 1.2.3 "$d/state"
[ "$(uploads)" = 0 ] || bad "an intent file over 4 KiB let an upload through"
# stdin: at most 1000 lines, as at most 1000 characters a line
for _ in $(seq 1001); do echo 'org.example a 2.0'; done > "$d/many"
run "bounds: over 1000 lines on stdin" 2 - "more than 1000 lines" -- await-served < "$d/many"
[ ! -s "$d/log" ] || bad "await-served asked repo1 about an over-long stdin: $(cat "$d/log")"
# a body over 1 MiB (--max-filesize) is no answer: every request central.sh makes is capped
head -c 2000000 /dev/zero | tr '\0' ' ' > "$d/huge"
answers '{"code": 200, "file": "'"$d/huge"'"}'
run "bounds: a listing over 1 MiB" 2 - "didn't list" "${gh[@]}" CENTRAL_BUDGET=2 CENTRAL_BACKOFF=1 -- state-fetch 1.2.3 "$d/state"
answers "$(pub true)" "$(pub true)"
run "bounds: every request is size-capped" 0 yes "2 of 2" "${creds[@]}" -- published org.example 1.0 a b
[ "$(wc -l < "$d/argv")" = 2 ] && ! grep -qv -- '--max-filesize ' "$d/argv" || bad "a request without --max-filesize: $(cat "$d/argv")"
: > "$d/script"
# backoff: it doubles up to CENTRAL_BACKOFF_MAX and no further; a Retry-After past the deadline stops at once
for _ in $(seq 40); do echo '{"code": 429, "body": ""}'; done > "$d/script"
run "bounds: the backoff doubles up to CENTRAL_BACKOFF_MAX" 2 - "backing off 2 s" CENTRAL_BUDGET=7 CENTRAL_BACKOFF=1 CENTRAL_BACKOFF_MAX=2 -- exists org.example thing 1.0
[[ $out == *"backing off 1 s"* && $out != *"backing off 4 s"* ]] || bad "the backoff past CENTRAL_BACKOFF_MAX: $out"
answers '{"code": 429, "body": "", "retry": 999999}'
start=$SECONDS
run "bounds: a Retry-After past the deadline stops at once" 2 - "would pass this check's 30 s" CENTRAL_BUDGET=30 -- exists org.example thing 1.0
(( SECONDS - start <= 3 )) && [ "$(requests /maven2/)" = 1 ] || bad "a Retry-After past the deadline: $(( SECONDS - start )) s, $(requests /maven2/) requests"
: > "$d/script"

# --- redirects: GitHub's artifact download follows one (-L), so the token must never reach the redirect's host ---------
# A second stub on another port speaks https, with a certificate for 127.0.0.1 that a test curl alone trusts (it adds
# --cacert after central.sh's leading -q; its own flags are as they are): what that stub receives is what a redirect's
# host would.
mkdir "$d/s2" "$d/tls-bin"; : > "$d/s2/script"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=127.0.0.1 -addext subjectAltName=IP:127.0.0.1 \
    -keyout "$d/s2/key.pem" -out "$d/s2/cert.pem" 2> /dev/null || { echo "FAILED: openssl made no certificate"; exit 1; }
python3 -I "$d/server.py" "$d/s2" "$d/s2/cert.pem" "$d/s2/key.pem" & server2=$!
for _ in $(seq 50); do [ -s "$d/s2/port" ] && break; sleep 0.1; done
port2=$(cat "$d/s2/port")
# (-q stays first: curl honours it only there, and would read a .curlrc)
printf '#!/bin/sh\nprintf "%%s\\n" "$*" >> "%s/argv"\n[ "$1" = -q ] || exit 97\nshift\nexec %s -q --cacert "%s" "$@"\n' "$d" "$(command -v curl)" "$d/s2/cert.pem" > "$d/tls-bin/curl"
chmod +x "$d/tls-bin/curl"
s2() { printf '%s\n' "$@" > "$d/s2/script"; : > "$d/s2/log"; }
fresh
answers "$(listing central-deployment-1.2.3 5 false)" '{"code": 302, "body": "", "location": "https://127.0.0.1:'"$port2"'/blob/intent.zip"}' \
    "$(listing central-deployment-1.2.3-id)"
s2 "$(zipped intent 'run=70 attempt=2')"
run "redirects: the download followed to https, no token sent there" 0 found "Found central-deployment-1.2.3 " "${gh[@]}" \
    CENTRAL_TEST_PATH="$d/tls-bin" -- state-fetch 1.2.3 "$d/state"
grep -q '^GET /repos/org/repo/actions/artifacts/5/zip Bearer ghs_SECRETgithubTOKEN ' "$d/log" || bad "the API host wasn't sent the token: $(cat "$d/log")"
[ "$(cat "$d/s2/log")" = "GET /blob/intent.zip - 0" ] || bad "the redirect's host got: $(cat "$d/s2/log")"
! grep -q -e ghs_ -e Bearer "$d/s2/log" || bad "the token went to the redirect's host"
[ "$(cat "$d/state/intent")" = "run=70 attempt=2" ] || bad "the redirected download: $(ls "$d/state")"
grep -q -- '--proto-redir =https' "$d/argv" || bad "no --proto-redir =https: $(cat "$d/argv")"
! grep -qv '^-q ' "$d/argv" || bad "a curl without -q first (the https stub's curl refuses it): $(cat "$d/argv")"
# ... and a redirect to http is never followed (--proto-redir =https): the second stub, now plain http (off Actions
# central.sh's own hosts may be http), is asked nothing
kill "$server2" 2> /dev/null; wait "$server2" 2> /dev/null || true; server2=""
rm -f "$d/s2/port"; python3 -I "$d/server.py" "$d/s2" & server2=$!
for _ in $(seq 50); do [ -s "$d/s2/port" ] && break; sleep 0.1; done
port2=$(cat "$d/s2/port")
fresh
{ listing central-deployment-1.2.3 5 false
  for _ in $(seq 20); do echo '{"code": 302, "body": "", "location": "http://127.0.0.1:'"$port2"'/blob/intent.zip"}'; done; } > "$d/script"
s2 "$(zipped intent 'run=70 attempt=2')"
run "redirects: a redirect to http isn't followed" 2 - "didn't give the artifact" "${gh[@]}" CENTRAL_BUDGET=3 CENTRAL_BACKOFF=1 \
    -- state-fetch 1.2.3 "$d/state"
[ ! -s "$d/s2/log" ] || bad "a redirect to http was followed: $(cat "$d/s2/log")"
[ -z "$(ls -A "$d/state")" ] || bad "a refused redirect left: $(ls "$d/state")"
kill "$server2" 2> /dev/null; wait "$server2" 2> /dev/null || true; server2=""
: > "$d/script"
# paths that start with "-" are no paths (a command would take them for options)
run "paths: a leading -" 2 - "not a path central.sh writes the jar to" -- fetch org.example thing 1.0 -o
run "paths: a leading - for the state dir" 2 - "not a state dir path" "${gh[@]}" -- state-fetch 1.2.3 --help

# say: the one sanitiser, for natives-central.sh too: no answer, no workflow command but its own
run "say: the sanitiser" 0 - "::warning::a : :error: : b # #[c" -- say warning $'a ::error:: b\n##[c'
[ "$(cat "$d/output")" = "" ] || bad "say wrote an answer"

# On Actions, /usr/bin/bash alone (central.sh's threat line): a copy of bash at another path is refused as a bad
# setting, before even say or a usage error, whether named or found first on PATH; /usr/bin/bash isn't, nor off Actions
mkdir "$d/otherbash"; cp /usr/bin/bash "$d/otherbash/bash"
refused="runs under /usr/bin/bash alone, and this is $d/otherbash/bash"
via=("$d/otherbash/bash")
run "bash: another bash on Actions" 2 - "$refused" GITHUB_ACTIONS=true -- say hello
run "bash: another bash on Actions, before a usage error" 2 - "$refused" GITHUB_ACTIONS=true -- nonsense
run "bash: another bash off Actions" 0 - hello -- say hello
run "bash: another bash, GITHUB_ACTIONS not exactly true" 0 - hello GITHUB_ACTIONS=TRUE -- say hello
# a bash at a path that would make a workflow command isn't named
mkdir "$d/odd%0A::error::x"; cp /usr/bin/bash "$d/odd%0A::error::x/bash"
via=("$d/odd%0A::error::x/bash")
run "bash: another bash at an odd path on Actions" 2 - "and this is a bash whose path central.sh doesn't print:" \
    GITHUB_ACTIONS=true -- say hello
[[ $out != *"odd%0A"* ]] || bad "bash: the odd path was printed: $out"
via=(env)
run "bash: another bash first on PATH, on Actions" 2 - "$refused" PATH="$d/otherbash:$PATH" GITHUB_ACTIONS=true \
    -- say hello
via=()
run "bash: /usr/bin/bash on Actions" 0 - hello GITHUB_ACTIONS=true -- say hello

# one host each: nothing in central.sh names another route to Maven Central
urls=$(grep -v '^[[:space:]]*#' "$here/central.sh" | grep -oE 'https://[A-Za-z0-9./-]+' | sort -u | tr '\n' ' ')
[ "$urls" = "https://api.github.com https://central.sonatype.com https://repo1.maven.org/maven2 " ] && echo "ok: three hosts" || bad "hosts: $urls"
# The variables the clean re-exec keeps, pinned, by what the re-exec'd process has: so whatever a formatter
# (spotlessApply stripping the list's trailing spaces) or an edit does to the list or its matching, the set central.sh
# runs with can't change unseen. A stand-in curl reads its parent's /proc/<pid>/environ: the environment the clean bash
# was started with (its own, and curl's, have the tokens unset by then). It writes names only, never values (cut -z:
# a line end in a value, as GH_TOKEN has below, can't start a name). The run is off Actions (CENTRAL_TEST_PATH is
# ignored there), so a widening only on Actions would go unseen here.
pinned='CENTRAL_BUDGET CENTRAL_BACKOFF CENTRAL_BACKOFF_MAX CENTRAL_POLL CENTRAL_PORTAL_URL REPO1_URL GITHUB_API_URL
  CENTRAL_DRY_RUN GITHUB_ACTIONS GITHUB_EVENT_NAME GITHUB_OUTPUT GITHUB_RUN_ID GITHUB_RUN_ATTEMPT GITHUB_REPOSITORY GH_TOKEN
  CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD RUNNER_TEMP CENTRAL_TEST_PATH PATH LC_ALL PWD OLDPWD SHLVL'
want_kept=$(tr -s '[:space:]' '\n' <<< "$pinned" | grep . | sort)
mkdir "$d/envbin" "$d/mut"
printf '#!/bin/sh\ncase "$(tr "\\0" " " < /proc/$PPID/cmdline)" in *--noprofile*) cut -z -d= -f1 < /proc/$PPID/environ | tr "\\0" "\\n" | sort > "%s/kept" ;; esac\nexec "%s/bin/curl" "$@"\n' "$d" "$d" > "$d/envbin/curl"
chmod +x "$d/envbin/curl"
# kept_by <central.sh> [NAME=value...]: the names the clean re-exec that runs curl started with, every pinned one set
# and canaries beside them (and the NAME=values given): a value for the list itself, near-miss names (a substring match
# would keep them), the settings the re-exec is there to drop, and exported functions (jq, and builtins the prologue
# calls). (A list that takes the caller's value keeps its names one re-exec only: the next, given no list, runs itself
# again without them, so what reaches curl is what this pins.)
kept_by() {
  rm -f "$d/kept"; answers "$(pub true)"
  # (a time limit: a list that drops a name bash itself exports, SHLVL, never looks clean, so it runs itself again for ever)
  timeout 20 env -i HOME="$d" PATH="$PATH" CENTRAL_TEST_PATH="$d/envbin:$d/bin" CENTRAL_PORTAL_URL="$base" REPO1_URL="$base/maven2" \
    GITHUB_API_URL="$base" CENTRAL_BUDGET=10 CENTRAL_BACKOFF=0 CENTRAL_BACKOFF_MAX=1 CENTRAL_POLL=1 CENTRAL_DRY_RUN=false \
    GITHUB_ACTIONS=false GITHUB_EVENT_NAME=push GITHUB_OUTPUT="$d/output" GITHUB_RUN_ID=77 GITHUB_RUN_ATTEMPT=1 \
    GITHUB_REPOSITORY=org/repo GH_TOKEN=$'ghs_SECRETgithubTOKEN\nLINE_IN_A_VALUE' "${creds[@]}" RUNNER_TEMP="$d" LC_ALL=C.UTF-8 \
    OLDPWD=/ SHLVL=5 \
    pro_keep=' CANARY_KEEP ' CANARY_KEEP=1 CANARY_X=1 PATHX=1 XPWD=1 GH_TOKEN2=1 CENTRAL_PORTAL=1 HTTPS_PROXY=http://127.0.0.1:9 \
    BASH_ENV=/dev/null TMPDIR="$d" ALL_PROXY=http://127.0.0.1:9 https_proxy=http://127.0.0.1:9 NO_PROXY='*' \
    CURL_CA_BUNDLE=/dev/null CURL_HOME="$d" SSL_CERT_FILE=/dev/null SSL_CERT_DIR=/dev/null SSLKEYLOGFILE=/dev/null \
    BASHOPTS=nocasematch SHELLOPTS=noglob IFS=x 'BASH_FUNC_jq%%=() { :; }' \
    'BASH_FUNC_compgen%%=() { :; }' 'BASH_FUNC_unset%%=() { :; }' 'BASH_FUNC_exit%%=() { :; }' \
    'BASH_FUNC_exec%%=() { :; }' "${@:2}" \
    "$1" exists org.example thing 1.0 > /dev/null 2>&1 || true
  if [ -s "$d/kept" ]; then cat "$d/kept"; else echo "(no clean re-exec seen)"; fi
}
got_kept=$(kept_by "$here/central.sh")
[ "$got_kept" = "$want_kept" ] && echo "ok: the clean re-exec starts with exactly the pinned variables" \
  || bad "the clean re-exec's variables differ from the pinned list: $(diff <(echo "$want_kept") <(echo "$got_kept") | grep '^[<>]' | tr '\n' ' ')"
# ... and the prologue itself, pinned by hash: the run above shows what reaches curl for the names it sets, but a kept
# name it sets no value for, or a skip of the re-exec behind one, would pass it. So any change between the prologue's
# markers fails here until the same change updates this hash, where a reviewer sees it.
prologue_of() { sed -n '/^# --- prologue: begin/,/^# --- prologue: end/p' "$1"; }   # <central.sh>
prologue_sha=fc678a570ce6c42778b583a6aa91ed214ed8884c5e64482eaf6d8ece3a2ce7af
got_sha=$(prologue_of "$here/central.sh" | sha256sum | cut -d' ' -f1)
if [ -z "$(prologue_of "$here/central.sh")" ]; then bad "central.sh has no prologue markers"
elif [ "$got_sha" = "$prologue_sha" ]; then echo "ok: central.sh's prologue is the reviewed one"
else bad "central.sh's prologue changed (sha256 $got_sha). Before setting prologue_sha in central-test.sh to it, check in the diff:
  the kept names (pro_keep) are what the re-exec must keep, and the pinned list here says the same; the cleanup (no
  exported function, PATH and LC_ALL fixed, every other variable dropped) is whole; every builtin it calls is in its
  unset -f line; no new way skips the re-exec. Then
  this test's run shows what reaches curl: it must pass, with no change to the run itself."
fi
# ... and nothing runs before it: the shebang as it is, then only comments and blank lines up to the begin marker.
# Code there (a builtin the prologue calls turned off, an if it sits in, BASH_ENV from env -S) is outside the hash.
before_prologue_ok() {   # <central.sh>
  awk 'NR == 1 { if ($0 != "#!/usr/bin/env bash") bad = 1; next } /^# --- prologue: begin/ { exit } !/^(#.*)?$/ { bad = 1 }
    END { exit bad }' "$1"
}
before_prologue_ok "$here/central.sh" && echo "ok: nothing in central.sh runs before its prologue" \
  || bad "central.sh has a shebang other than #!/usr/bin/env bash, or a line before its prologue that isn't a comment"
# ... and the pin sees what it is there to see: each of these copies of central.sh changes the set, and must differ
mutant() {   # <name> <sed script>
  sed -E "$2" "$here/central.sh" > "$d/mut/central.sh"; chmod +x "$d/mut/central.sh"
  if cmp -s "$here/central.sh" "$d/mut/central.sh"; then bad "mutant '$1' changed nothing in central.sh"; return; fi
  [ "$(kept_by "$d/mut/central.sh")" != "$want_kept" ] && echo "ok: the pin catches $1" || bad "the pin misses $1"
}
mutant "a name added" "s/^(pro_keep=' )/\1CANARY_X /"
mutant "a name dropped" "s/ RUNNER_TEMP / /"
mutant "the last name's trailing space stripped" "s/ SHLVL '/ SHLVL'/"
mutant "the list in an if false" "s/^(pro_keep='.*)$/if false; then \1/; s/^(pro_keep\+='.* SHLVL ')$/\1; fi/"
mutant "a substring match" 's/\*" \$pro_name "\*/*"$pro_name"*/g'
mutant "a setting it drops kept (TMPDIR)" "s/ SHLVL '/ SHLVL TMPDIR '/"
mutant "the builtins left to a function of their name" 's/^POSIXLY_CORRECT=y; unset -f .*; unset POSIXLY_CORRECT$/:/'
mutant "unset, exit and exec left to a function of their name" 's/^(POSIXLY_CORRECT=y; unset -f compgen shopt set) unset export exit exec;/\1;/'
# ... and the posix mode it takes them back in leaves the script's options as bash starts them (inherit_errexit off)
errexit=$(env -i PATH=/usr/bin:/bin LC_ALL=C /usr/bin/bash --noprofile --norc -c \
  "$(sed -n '/^# --- prologue: begin/,/^IFS=/p' "$here/central.sh")"$'\nshopt -q inherit_errexit && echo on || echo off')
[ "$errexit" = off ] && echo "ok: the prologue leaves inherit_errexit off" || bad "the prologue leaves inherit_errexit $errexit"
# ... and the hash sees a change the run can't: a kept name it never sets, and a skip of the re-exec
for m in "s/ SHLVL '/ SHLVL NEVER_SET_X '/" "s/^pro_clean=yes$/pro_clean=yes; [[ -n \${NEVER_SET_Y:-} ]] \&\& pro_clean=skip/"; do
  sed -E "$m" "$here/central.sh" > "$d/mut/central.sh"
  if cmp -s "$here/central.sh" "$d/mut/central.sh"; then bad "the hash self-test's sed changed nothing ($m)"; continue; fi
  [ "$(prologue_of "$d/mut/central.sh" | sha256sum | cut -d' ' -f1)" != "$prologue_sha" ] \
    && [ "$(kept_by "$d/mut/central.sh")" = "$want_kept" ] \
    && echo "ok: the prologue hash catches what the run can't ($m)" || bad "the prologue hash self-test ($m)"
done
# ... and the check before it sees what neither can: code before the marker that undoes the cleanup when a variable is
# set (here compgen turned off: with the variable set, every variable reaches curl), and a shebang that sets BASH_ENV
undo="s/^(# --- prologue: begin)/[[ -z \${NEVER_SET_Z:-} ]] || enable -n compgen\n\1/"
for m in "$undo" \
    "1s|.*|#!/usr/bin/env -S BASH_ENV=/dev/null bash|"; do
  sed -E "$m" "$here/central.sh" > "$d/mut/central.sh"
  if cmp -s "$here/central.sh" "$d/mut/central.sh"; then bad "the before-prologue self-test's sed changed nothing ($m)"; continue; fi
  [ "$(prologue_of "$d/mut/central.sh" | sha256sum | cut -d' ' -f1)" = "$prologue_sha" ] \
    && [ "$(kept_by "$d/mut/central.sh")" = "$want_kept" ] && ! before_prologue_ok "$d/mut/central.sh" \
    && echo "ok: the before-prologue check catches what the hash and the run can't ($m)" || bad "the before-prologue self-test ($m)"
done
sed -E "$undo" "$here/central.sh" > "$d/mut/central.sh"
[ "$(kept_by "$d/mut/central.sh" NEVER_SET_Z=1)" != "$want_kept" ] \
  && echo "ok: the before-prologue mutant undoes the cleanup" \
  || bad "the before-prologue mutant leaves the cleanup whole, so its self-test shows nothing"

[ "$fail" = 0 ] && echo "central.sh: all pass"
exit $fail
