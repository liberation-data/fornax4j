#!/usr/bin/env bash
# natives-central.sh against a Maven Central made up here (a local HTTP server, which .github/scripts/central.sh asks as
# it would repo1.maven.org and the Central Portal): when the release builds ONNX Runtime's jars, when it takes Central's,
# and each way it refuses to; then ffmpeg's, whose jars hold several libraries each, and the engines'.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
server=""
trap '[ -z "$server" ] || kill "$server" 2> /dev/null; rm -rf "${d:?}"' EXIT
v=1.29.0-1
# repo1: /maven2/<path> is $d/central/<path> (429 to everything while $d/throttled exists); the Portal's published is
# true for an artifact named in $d/published; GitHub's artifacts API lists the artifact <name> when $d/artifacts/<name>
# exists (a file holding the intent marker), and serves it as a zip. Each request is logged to $d/log.
cat > "$d/server.py" <<'PY'
import http.server, io, json, os, sys, urllib.parse, zipfile, zlib
d = sys.argv[1]
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        with open(d + '/log', 'a') as log: log.write(self.command + ' ' + self.path + '\n')
        u = urllib.parse.urlparse(self.path)
        if os.path.exists(d + '/throttled'): code, out = 429, b''
        elif u.path == '/api/v1/publisher/published':
            name = urllib.parse.parse_qs(u.query)['name'][0]
            names = open(d + '/published').read().split() if os.path.exists(d + '/published') else []
            code, out = 200, json.dumps({'published': name in names}).encode()
        elif u.path == '/repos/org/repo/actions/artifacts':
            name = urllib.parse.parse_qs(u.query)['name'][0]
            arts = [{'id': zlib.crc32(name.encode()), 'name': name, 'expired': False}] if os.path.isfile(d + '/artifacts/' + name) else []
            code, out = 200, json.dumps({'total_count': len(arts), 'artifacts': arts}).encode()
        elif u.path.startswith('/repos/org/repo/actions/artifacts/') and u.path.endswith('/zip'):
            code, out = 404, b''
            for name in os.listdir(d + '/artifacts') if os.path.isdir(d + '/artifacts') else []:
                if str(zlib.crc32(name.encode())) == u.path.split('/')[-2]:
                    b = io.BytesIO()
                    with zipfile.ZipFile(b, 'w') as z: z.writestr('id' if name.endswith('-id') else 'intent', open(d + '/artifacts/' + name).read())
                    code, out = 200, b.getvalue()
        elif u.path.startswith('/maven2/') and os.path.isfile(d + '/central/' + u.path[8:]):
            code, out = 200, open(d + '/central/' + u.path[8:], 'rb').read()
        else: code, out = 404, b''
        self.send_response(code); self.send_header('Content-Length', str(len(out))); self.end_headers()
        self.wfile.write(out)
    def log_message(self, *args): pass
s = http.server.ThreadingHTTPServer(('127.0.0.1', 0), H)
open(d + '/port', 'w').write(str(s.server_port))
s.serve_forever()
PY
python3 -I "$d/server.py" "$d" & server=$!
for _ in $(seq 50); do [ -s "$d/port" ] && break; sleep 0.1; done
base="http://127.0.0.1:$(cat "$d/port")"
# off GitHub Actions as far as central.sh knows (it lets tests replace the hosts), with short waits on a throttle
unset GITHUB_ACTIONS GITHUB_EVENT_NAME PORTAL_ANSWER CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD GH_TOKEN RELEASE_VERSION
export REPO1_URL=$base/maven2 CENTRAL_PORTAL_URL=$base GITHUB_API_URL=$base CENTRAL_BUDGET=4 CENTRAL_BACKOFF=1 CENTRAL_BACKOFF_MAX=1
# kept's answer, from the step before check: no run kept an upload that may carry the jars (tested below)
export KEPT_ANSWER=none GITHUB_REPOSITORY=org/repo
props() {
  cat > "$d/onnxruntime.properties" <<EOF
# a comment, with artifact.version=0 in it
version=1.29.0
source.repository=https://example.invalid/onnxruntime
source.commit=c0ffee
platforms=linux-x86_64,macos-aarch64
artifact.version=$v
artifact.inputs=1nputs
EOF
  for pin in "$@"; do echo "$pin" >> "$d/onnxruntime.properties"; done
}
# a jar as the release publishes it: the library under org/fornax4j/natives/<platform>/, and SOURCE.txt
jar() {   # <repository> <platform> <library bytes, or - for none> [SOURCE.txt]
  local dir="$1/org/fornax4j/fornax-onnxruntime-$2/$v" lib=libonnxruntime.so w="$d/work/$2"
  case $2 in macos-*) lib=libonnxruntime.dylib ;; esac
  rm -rf "$w"; mkdir -p "$dir" "$w/org/fornax4j/natives/$2" "$w/META-INF/onnxruntime"
  [ "$3" = - ] || printf '%s' "$3" > "$w/org/fornax4j/natives/$2/$lib"
  printf '%s\n' "${4-ONNX Runtime 1.29.0, built from source without telemetry.
repository: https://example.invalid/onnxruntime
commit: c0ffee
flags: --config Release
inputs: 1nputs
runner: test}" > "$w/META-INF/onnxruntime/SOURCE.txt"
  rm -f "$dir/fornax-onnxruntime-$2-$v.jar"
  (cd "$w" && zip -qr "$dir/fornax-onnxruntime-$2-$v.jar" .)
}
sha() { printf '%s' "$1" | sha256sum | cut -d' ' -f1; }
pins=("artifact.sha256.linux-x86_64=$(sha linux-lib)" "artifact.sha256.macos-aarch64=$(sha mac-lib)")
on_central() { rm -rf "$d/central"; jar "$d/central" linux-x86_64 linux-lib; jar "$d/central" macos-aarch64 mac-lib; }
expect() {
  local want=$1 text=$2 got=0 out
  : > "$d/github-output"
  out=$(NATIVES_PROPERTIES=$d/onnxruntime.properties \
        GITHUB_OUTPUT=$d/github-output "$here/natives-central.sh" onnxruntime "${@:3}" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: expected $want and '$text', got $got: $out"; exit 1; }
}

# Central hasn't got it: build and publish
rm -rf "$d/central"; props; expect 0 "on_central=false" check
grep -qx 'on_central=false' "$d/github-output" || { echo "FAILED: no on_central=false in GITHUB_OUTPUT"; exit 1; }
# ... but pins were left from the version before
props "${pins[@]}"; expect 1 "delete those lines" check

# Central has it, and each jar is the one pinned: take Central's
on_central; props "${pins[@]}"; expect 0 "on_central=true" check
grep -qx 'on_central=true' "$d/github-output" || { echo "FAILED: no on_central=true in GITHUB_OUTPUT"; exit 1; }
expect 0 "doesn't build or publish it" check
# the pins not recorded yet: Central's SHA-256 is named, for checking against what the release printed
props "${pins[0]}"; expect 1 "artifact.sha256.macos-aarch64 as the release that published it printed it (RELEASING.md), after checking it is $(sha mac-lib)" check
props; expect 1 "pins none" check
# a library unlike the pinned one
props "${pins[0]}" "artifact.sha256.macos-aarch64=$(sha other)"; expect 1 "has library SHA-256 $(sha mac-lib), not the pinned $(sha other)" check
# a jar without its library (a Linux library in the macOS jar isn't it)
props "${pins[@]}"; jar "$d/central" macos-aarch64 -; expect 1 "has no org/fornax4j/natives/macos-aarch64/libonnxruntime.dylib" check
# a jar built from other inputs, though its library is the pinned one: the inputs changed without a new version
for line in 'inputs: 0ther' 'commit: decaf' 'repository: https://example.invalid/fork'; do
  src=$(printf 'ONNX Runtime 1.29.0, built.\nrepository: https://example.invalid/onnxruntime\ncommit: c0ffee\ninputs: 1nputs\n' | sed "s|^${line%%:*}: .*|$line|")
  on_central; jar "$d/central" linux-x86_64 linux-lib "$src"; expect 1 "SOURCE.txt has no '${line%%:*}: " check
done
on_central; jar "$d/central" linux-x86_64 linux-lib 'ONNX Runtime 1.28.0, built.
repository: https://example.invalid/onnxruntime
commit: c0ffee
inputs: 1nputs'; expect 1 "isn't ONNX Runtime 1.29.0" check
on_central; jar "$d/central" linux-x86_64 linux-lib ''; expect 1 "isn't ONNX Runtime 1.29.0" check

# some platforms there and some not: a platform added without a new version
on_central; rm -rf "$d/central/org/fornax4j/fornax-onnxruntime-macos-aarch64"; expect 1 "but not for macos-aarch64: raise artifact.version" check
# couldn't tell, or couldn't download: neither build nor reuse, but try again
on_central; props; touch "$d/throttled"; expect 2 "couldn't tell" check; rm "$d/throttled"
# one GET each from repo1, and nothing else: the jar is wanted when it is there, and a 404 says it isn't
on_central; props "${pins[@]}"; : > "$d/log"; expect 0 "on_central=true" check
[ "$(cat "$d/log")" = "GET /maven2/org/fornax4j/fornax-onnxruntime-linux-x86_64/$v/fornax-onnxruntime-linux-x86_64-$v.jar
GET /maven2/org/fornax4j/fornax-onnxruntime-macos-aarch64/$v/fornax-onnxruntime-macos-aarch64-$v.jar" ] \
    || { echo "FAILED: the requests: $(cat "$d/log")"; exit 1; }
on_central; rm -rf "$d/central/org/fornax4j/fornax-onnxruntime-macos-aarch64"; expect 1 "but not for macos-aarch64" check
# the Portal's answer, from the step before (#1126): no is none there, without a request; yes is all there, and a jar
# repo1 doesn't serve yet is couldn't tell; mixed stops the release; anything else is couldn't tell
on_central; props; : > "$d/log"; PORTAL_ANSWER=no expect 0 "on_central=false" check
[ ! -s "$d/log" ] || { echo "FAILED: asked repo1 when the Portal said no: $(cat "$d/log")"; exit 1; }
props "${pins[@]}"; PORTAL_ANSWER=no expect 1 "delete those lines" check
PORTAL_ANSWER=yes expect 0 "on_central=true" check
rm -rf "$d/central/org/fornax4j/fornax-onnxruntime-macos-aarch64"; PORTAL_ANSWER=yes expect 2 "doesn't serve it yet" check
on_central; PORTAL_ANSWER=mixed expect 1 "but not all: raise artifact.version" check
PORTAL_ANSWER=maybe expect 2 "PORTAL_ANSWER is" check
# ... and inputs, on a pull request, never takes it
rm -rf "$d/central"; props; PORTAL_ANSWER=yes expect 0 "isn't on Maven Central" inputs
# portal: the Central Portal, asked about each platform's jar (the token's step), answering as central.sh does
on_central; printf 'fornax-onnxruntime-linux-x86_64 fornax-onnxruntime-macos-aarch64' > "$d/published"; : > "$d/log"
CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass expect 0 "answer=yes" portal
grep -qx 'answer=yes' "$d/github-output" || { echo "FAILED: portal wrote no answer=yes"; exit 1; }
! grep -q /maven2/ "$d/log" || { echo "FAILED: portal asked repo1: $(cat "$d/log")"; exit 1; }
printf 'fornax-onnxruntime-linux-x86_64' > "$d/published"
CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass expect 0 "answer=mixed" portal
rm "$d/published"; CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass expect 0 "answer=no" portal
touch "$d/throttled"; CENTRAL_PORTAL_USERNAME=user CENTRAL_PORTAL_PASSWORD=secret-pass expect 2 "couldn't tell" portal; rm "$d/throttled"
[ ! -s "$d/github-output" ] || { echo "FAILED: an answer when the Portal couldn't tell"; exit 1; }
expect 2 "must be set" portal
# out of budget: couldn't tell, not a guess
on_central; props; out=$(NATIVES_PROPERTIES=$d/onnxruntime.properties \
    CENTRAL_BUDGET=0 "$here/natives-central.sh" onnxruntime check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *"past this check's budget"* ]] || { echo "FAILED: out of budget: $rc $out"; exit 1; }
# a throttled download, pinned or not: couldn't tell
on_central; props "${pins[@]}"; touch "$d/throttled"; expect 2 "couldn't tell whether fornax-onnxruntime-linux-x86_64" check
props "${pins[0]}"; expect 2 "couldn't tell" check; rm "$d/throttled"
# a jar already downloaded needs none of the budget: the budget spent on the GETs isn't "couldn't tell"
mkdir -p "$d/slow"; printf '#!/bin/sh\nsleep 3\nexec %s "$@"\n' "$(command -v curl)" > "$d/slow/curl"; chmod +x "$d/slow/curl"
on_central; props "${pins[@]}"
out=$(CENTRAL_TEST_PATH="$d/slow" NATIVES_PROPERTIES=$d/onnxruntime.properties \
    CENTRAL_BUDGET=5 "$here/natives-central.sh" onnxruntime check 2>&1) && rc=0 || rc=$?
[ "$rc" = 0 ] && [[ $out == *"on_central=true"* ]] || { echo "FAILED: the budget spent, every jar downloaded: $rc $out"; exit 1; }

# "none there" needs kept's none too (#1126 review): the Portal's no or repo1's 404 can't see a deployment on its way
rm -rf "$d/central"; props
KEPT_ANSWER=found PORTAL_ANSWER=no expect 2 "may carry them (couldn't tell)" check
[ ! -s "$d/github-output" ] || { echo "FAILED: on_central with a kept upload: $(cat "$d/github-output")"; exit 1; }
KEPT_ANSWER=found expect 2 "Deployments, find the deployments named fornax4j-" check
KEPT_ANSWER=found expect 2 "delete the artifacts central-deployment-<version> and central-deployment-<version>-id" check
# ... and a fake-Portal dry run's guidance names its own artifacts (central.sh state-fetch's names there)
KEPT_ANSWER=found CENTRAL_DRY_RUN=true GITHUB_RUN_ID=77 expect 2 "delete the artifacts dryrun-77-central-deployment-<version> and dryrun-77-central-deployment-<version>-id" check
KEPT_ANSWER='' PORTAL_ANSWER=no expect 2 "couldn't tell whether any run kept" check
KEPT_ANSWER=maybe expect 2 "couldn't tell whether any run kept" check
# the "no" guard, every way in: the Portal's no (or, when it can't tell, repo1's 404s) without kept=none is never
# on_central=false, nor any answer; with kept=none it is
rm -rf "$d/central"; props
for kept in found '' maybe NONE ' none' 'none x'; do
  for portal in no ''; do
    KEPT_ANSWER=$kept PORTAL_ANSWER=$portal expect 2 "couldn't tell" check
    [ ! -s "$d/github-output" ] || { echo "FAILED: kept '$kept', Portal '$portal': $(cat "$d/github-output")"; exit 1; }
  done
done
for portal in no ''; do
  KEPT_ANSWER=none PORTAL_ANSWER=$portal expect 0 "on_central=false" check
  grep -qx 'on_central=false' "$d/github-output" || { echo "FAILED: kept none, Portal '$portal': no on_central=false"; exit 1; }
done
# ... and inputs, deciding nothing, doesn't need it; nor does "all there"
KEPT_ANSWER='' expect 0 "isn't on Maven Central" inputs
on_central; props "${pins[@]}"; KEPT_ANSWER='' expect 0 "on_central=true" check
# kept: GitHub's listing of this release's artifacts (and, for the engines', artifact.version's)
rm -rf "$d/artifacts"; mkdir "$d/artifacts"
GH_TOKEN=ghs_x RELEASE_VERSION=0.4.8 expect 0 "kept=none" kept
grep -qx 'kept=none' "$d/github-output" || { echo "FAILED: kept wrote no kept=none"; exit 1; }
grep -q 'name=central-deployment-0.4.8&' "$d/log" || { echo "FAILED: kept didn't ask for the release's artifacts: $(cat "$d/log")"; exit 1; }
printf 'run=1 attempt=1\n' > "$d/artifacts/central-deployment-0.4.8"
GH_TOKEN=ghs_x RELEASE_VERSION=0.4.8 expect 0 "kept=found" kept
grep -qx 'kept=found' "$d/github-output" || { echo "FAILED: kept wrote no kept=found"; exit 1; }
GH_TOKEN=ghs_x RELEASE_VERSION=../x expect 2 "couldn't tell whether any run kept" kept
[ ! -s "$d/github-output" ] || { echo "FAILED: kept answered on a bad version"; exit 1; }
expect 2 "couldn't tell" kept
# what reaches the log from a jar or the properties goes through central.sh say: no workflow command, no control character
on_central; props "${pins[@]}"; jar "$d/central" linux-x86_64 linux-lib $'ONNX Runtime 1.28.0 ::error::INJECTED\r##[error]x'
expect 1 "isn't ONNX Runtime 1.29.0" check
out=$(NATIVES_PROPERTIES=$d/onnxruntime.properties "$here/natives-central.sh" onnxruntime check 2>&1) || true
! sed -E 's/^::(error|warning|notice):://' <<< "$out" | grep -qF -e '::' -e '##[' || { echo "FAILED: a workflow command from SOURCE.txt reached the log: $out"; exit 1; }
[[ $out != *$'\r'* ]] || { echo "FAILED: a carriage return reached the log"; exit 1; }
# a NUL in SOURCE.txt: no "ignored null byte" from bash
on_central; jar "$d/central" linux-x86_64 linux-lib "$(printf 'ONNX Runtime 1.29.0, built.\nrepository: https://example.invalid/onnxruntime\ncommit: c0ffee\ninputs: 1nputs')"
printf 'ONNX Runtime 1.29.0, b\0uilt.\ninputs: 1nputs\n' > "$d/work/linux-x86_64/META-INF/onnxruntime/SOURCE.txt"
(cd "$d/work/linux-x86_64" && rm -f "$d/central/org/fornax4j/fornax-onnxruntime-linux-x86_64/$v/fornax-onnxruntime-linux-x86_64-$v.jar" && zip -qr "$d/central/org/fornax4j/fornax-onnxruntime-linux-x86_64/$v/fornax-onnxruntime-linux-x86_64-$v.jar" .)
out=$(NATIVES_PROPERTIES=$d/onnxruntime.properties "$here/natives-central.sh" onnxruntime check 2>&1) || true
[[ $out != *"null byte"* ]] || { echo "FAILED: bash warned of a null byte: $out"; exit 1; }
# values from the properties file that go into paths, URLs and the log: checked first
props; sed -i 's/^artifact.version=.*/artifact.version=::error::x/' "$d/onnxruntime.properties"; expect 2 "artifact.version isn't a version" check
props; sed -i 's/^platforms=.*/platforms=linux-x86_64,..\/x/' "$d/onnxruntime.properties"; expect 2 "isn't a platform" check

# inputs, for a pull request that changes them: Central's SOURCE.txt must name them, pins or none
rm -rf "$d/central"; props; expect 0 "isn't on Maven Central: the release builds it" inputs
# artifact.version raised, but the pins for the one before left: caught on the pull request, not at the release
props "${pins[@]}"; expect 1 "delete those lines" inputs
on_central; props "${pins[@]}"; expect 0 "each is the jar pinned here" inputs
on_central; jar "$d/central" linux-x86_64 linux-lib 'ONNX Runtime 1.29.0, built.
repository: https://example.invalid/onnxruntime
commit: c0ffee
inputs: 0ther'; expect 1 "SOURCE.txt has no 'inputs: 1nputs' (raise artifact.version)" inputs
on_central; props; touch "$d/throttled"; expect 2 "couldn't tell" inputs; rm "$d/throttled"
# inputs agrees with check in every state Central and the pins can be in, so a pull request that passes doesn't stop
# the release after the tag: a pin missing, or unlike Central's jar
on_central; props "${pins[0]}"; expect 1 "pins none" inputs
on_central; props "${pins[0]}" "artifact.sha256.macos-aarch64=$(sha other)"; expect 1 "not the pinned $(sha other)" inputs
# a platform added first in platforms= without a new artifact.version, and the pins deleted
on_central; props; sed -i 's/^platforms=/platforms=linux-aarch64,/' "$d/onnxruntime.properties"
expect 1 "but not for linux-aarch64: raise artifact.version" inputs; expect 1 "but not for linux-aarch64" check
# a later platform's jar from other inputs
on_central; props "${pins[@]}"; jar "$d/central" macos-aarch64 mac-lib 'ONNX Runtime 1.29.0, built.
repository: https://example.invalid/onnxruntime
commit: c0ffee
inputs: 0ther'; expect 1 "macos-aarch64 1.29.0-1 on Maven Central wasn't built from these inputs" inputs
# inputs writes no on_central: it decides nothing
on_central; props "${pins[@]}"; expect 0 "on Maven Central" inputs
[ ! -s "$d/github-output" ] || { echo "FAILED: inputs wrote to GITHUB_OUTPUT"; exit 1; }
touch "$d/throttled"; expect 2 "couldn't tell" inputs; rm "$d/throttled"

# pins: the lines to record, from the jars a release signed into its local repository
rm -rf "$d/m2"; jar "$d/m2" linux-x86_64 linux-lib; jar "$d/m2" macos-aarch64 mac-lib; props
expect 0 "${pins[0]}"$'\n'"${pins[1]}" pins "$d/m2"
rm "$d/m2/org/fornax4j/fornax-onnxruntime-macos-aarch64/$v/fornax-onnxruntime-macos-aarch64-$v.jar"; expect 1 "no $d/m2/org/fornax4j/fornax-onnxruntime-macos-aarch64" pins "$d/m2"
jar "$d/m2" macos-aarch64 -; expect 1 "has no org/fornax4j/natives/macos-aarch64/libonnxruntime.dylib" pins "$d/m2"
expect 2 "usage" nonsense

# the onnxruntime.properties that is here is one it reads: its version, platforms and pins
real=$here/../native/onnxruntime/onnxruntime.properties
rv=$(sed -n 's/^artifact\.version=//p' "$real") rp=$(sed -n 's/^platforms=//p' "$real")
rm -rf "$d/central"
# against the empty Central made up here, never the real one: offline, and the same answer before and after a release
out=$(NATIVES_PROPERTIES=$real "$here/natives-central.sh" onnxruntime check 2>&1) && rc=0 || rc=$?
if grep -q '^artifact\.sha256\.' "$real"; then want=1 text="delete those lines"; else want=0 text="fornax-onnxruntime-* $rv isn't on Maven Central"; fi
[ "$rc" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: the real onnxruntime.properties: $rc $out"; exit 1; }
out=$(NATIVES_PROPERTIES=$real "$here/natives-central.sh" onnxruntime pins "$d/none" 2>&1) && rc=0 || rc=$?
[ "$rc" = 1 ] && [ "$out" = "no $d/none/org/fornax4j/fornax-onnxruntime-${rp%%,*}/$rv/fornax-onnxruntime-${rp%%,*}-$rv.jar" ] \
    || { echo "FAILED: pins for the real onnxruntime.properties: $rc $out"; exit 1; }
# artifact.inputs hashes LICENSE's bytes (settings.gradle): a CRLF checkout (Git for Windows) would fail every build
[ "$(git -C "$here/.." check-attr eol native/onnxruntime/LICENSE)" = "native/onnxruntime/LICENSE: eol: lf" ] \
    || { echo "FAILED: native/onnxruntime/LICENSE isn't eol=lf in .gitattributes"; exit 1; }

# ffmpeg's jars: several libraries each, pinned by the SHA-256 of their sha256sum list, and the shim always among them
fv=9.1-1
ffprops() {
  cat > "$d/ffmpeg.properties" <<EOF
version=9.1
source.repository=https://example.invalid/ffmpeg
source.commit=f00d
platforms=linux-x86_64,windows-x86_64
artifact.version=$fv
artifact.inputs=ffInputs
EOF
  for pin in "$@"; do echo "$pin" >> "$d/ffmpeg.properties"; done
}
ffjar() {   # <repository> <platform> <shim bytes, or - for none> [codec bytes]
  local dir="$1/org/fornax4j/fornax-ffmpeg-$2/$fv" w="$d/ffwork/$2" shim=libfornax_av.so codec=libavcodec.so.63
  case $2 in windows-*) shim=fornax_av.dll codec=avcodec-63.dll ;; esac
  rm -rf "$w"; mkdir -p "$dir" "$w/org/fornax4j/natives/$2" "$w/META-INF/ffmpeg"
  [ "$3" = - ] || printf '%s' "$3" > "$w/org/fornax4j/natives/$2/$shim"
  printf '%s' "${4:-codec $2}" > "$w/org/fornax4j/natives/$2/$codec"
  printf 'FFmpeg 9.1: libavutil, ..., for %s.\nrepository: https://example.invalid/ffmpeg\ncommit: f00d\ninputs: ffInputs\n' "$2" > "$w/META-INF/ffmpeg/SOURCE.txt"
  rm -f "$dir/fornax-ffmpeg-$2-$fv.jar"
  (cd "$w" && zip -qr "$dir/fornax-ffmpeg-$2-$fv.jar" .)
}
# the pin: sha256sum's list of the folder's files, sorted by name, hashed
ffpin() {   # <shim file> <shim bytes> <codec file> <codec bytes>
  { printf '%s  %s\n' "$(sha "$2")" "$1"; printf '%s  %s\n' "$(sha "$4")" "$3"; } | LC_ALL=C sort -k2 | sha256sum | cut -d' ' -f1
}
ffpins=("artifact.sha256.linux-x86_64=$(ffpin libfornax_av.so linux-shim libavcodec.so.63 'codec linux-x86_64')"
        "artifact.sha256.windows-x86_64=$(ffpin fornax_av.dll win-shim avcodec-63.dll 'codec windows-x86_64')")
ffexpect() {
  local want=$1 text=$2 got=0 out
  out=$(NATIVES_PROPERTIES=$d/ffmpeg.properties \
        "$here/natives-central.sh" ffmpeg "${@:3}" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: ffmpeg: expected $want and '$text', got $got: $out"; exit 1; }
}
rm -rf "$d/central"; ffprops; ffexpect 0 "fornax-ffmpeg-* $fv isn't on Maven Central" check
ffjar "$d/central" linux-x86_64 linux-shim; ffjar "$d/central" windows-x86_64 win-shim
ffprops "${ffpins[@]}"; ffexpect 0 "on_central=true" check
ffprops "${ffpins[0]}" "artifact.sha256.windows-x86_64=$(sha other)"; ffexpect 1 "not the pinned $(sha other)" check
# another library beside the same shim is another pin
ffprops "${ffpins[@]}"; ffjar "$d/central" linux-x86_64 linux-shim 'another codec'
ffexpect 1 "fornax-ffmpeg-linux-x86_64 $fv on Maven Central has library SHA-256" check
ffjar "$d/central" linux-x86_64 -; ffexpect 1 "has no org/fornax4j/natives/linux-x86_64/libfornax_av.so" check
ffjar "$d/central" linux-x86_64 linux-shim; ffexpect 0 "each is the jar pinned here" inputs
rm -rf "$d/m2"; ffjar "$d/m2" linux-x86_64 linux-shim; ffjar "$d/m2" windows-x86_64 win-shim; ffprops
ffexpect 0 "${ffpins[0]}"$'\n'"${ffpins[1]}" pins "$d/m2"
# the ffmpeg.properties that is here is one it reads
real=$here/../native/ffmpeg/ffmpeg.properties
rm -rf "$d/central"
out=$(NATIVES_PROPERTIES=$real "$here/natives-central.sh" ffmpeg check 2>&1) && rc=0 || rc=$?
if grep -q '^artifact\.sha256\.' "$real"; then want=1 text="delete those lines"; else want=0 text="isn't on Maven Central"; fi
[ "$rc" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: the real ffmpeg.properties: $rc $out"; exit 1; }
# the engines' jars (#795): packed libraries and their natives.sha256 list, pinned by that list's SHA-256, with the stamp
# beside them naming artifact.version and the inputs hash
nv=0.4.4
nprops() {
  printf 'platforms=linux-x86_64-vulkan,macos-aarch64-metal\nartifact.version=%s\nartifact.inputs=nInputs\n' "$nv" > "$d/natives.properties"
  for pin in "$@"; do echo "$pin" >> "$d/natives.properties"; done
}
njar() {   # <repository> <platform> <list bytes, or - for none> [inputs in the stamp] [version in the stamp]
  local dir="$1/org/fornax4j/fornax-natives-$2/$nv" w="$d/nwork/$2"
  rm -rf "$w"; mkdir -p "$dir" "$w/org/fornax4j/natives/$2"
  [ "$3" = - ] || printf '%s' "$3" > "$w/org/fornax4j/natives/$2/natives.sha256"
  printf 'xz %s' "$2" > "$w/org/fornax4j/natives/$2/natives.tar.xz"
  printf 'Fornax4j natives %s: llama.cpp, ..., for %s.\ninputs: %s\n' "${5:-$nv}" "$2" "${4:-nInputs}" > "$w/org/fornax4j/natives/$2/SOURCE.txt"
  rm -f "$dir/fornax-natives-$2-$nv.jar"
  (cd "$w" && zip -qr "$dir/fornax-natives-$2-$nv.jar" .)
}
npins=("artifact.sha256.linux-x86_64-vulkan=$(sha 'list linux')" "artifact.sha256.macos-aarch64-metal=$(sha 'list mac')")
nexpect() {
  local want=$1 text=$2 got=0 out
  out=$(NATIVES_PROPERTIES=$d/natives.properties \
        "$here/natives-central.sh" natives "${@:3}" 2>&1) || got=$?
  [ "$got" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: natives: expected $want and '$text', got $got: $out"; exit 1; }
}
rm -rf "$d/central"; nprops; nexpect 0 "fornax-natives-* $nv isn't on Maven Central" check
njar "$d/central" linux-x86_64-vulkan 'list linux'; njar "$d/central" macos-aarch64-metal 'list mac'
nprops "${npins[@]}"; nexpect 0 "on_central=true" check
nprops "${npins[0]}" "artifact.sha256.macos-aarch64-metal=$(sha other)"; nexpect 1 "not the pinned $(sha other)" check
nprops "${npins[@]}"; njar "$d/central" linux-x86_64-vulkan 'list linux' otherInputs
nexpect 1 "has no 'inputs: nInputs' (raise artifact.version)" check
njar "$d/central" linux-x86_64-vulkan 'list linux' nInputs 0.4.3; nexpect 1 "isn't Fornax4j natives $nv" check
njar "$d/central" linux-x86_64-vulkan -; nexpect 1 "has no org/fornax4j/natives/linux-x86_64-vulkan/natives.sha256" check
njar "$d/central" linux-x86_64-vulkan 'list linux'; nexpect 0 "each is the jar pinned here" inputs
rm -rf "$d/m2"; njar "$d/m2" linux-x86_64-vulkan 'list linux'; njar "$d/m2" macos-aarch64-metal 'list mac'; nprops
nexpect 0 "${npins[0]}"$'\n'"${npins[1]}" pins "$d/m2"
# kept, for the engines': artifact.version is the release that first published them, so its upload is asked about too
rm -rf "$d/artifacts"; mkdir "$d/artifacts"; nprops; : > "$d/log"
GH_TOKEN=ghs_x RELEASE_VERSION=0.4.8 nexpect 0 "kept=none" kept
grep -q 'name=central-deployment-0.4.8&' "$d/log" && grep -q "name=central-deployment-$nv&" "$d/log" \
    || { echo "FAILED: natives kept didn't ask for both releases' artifacts: $(cat "$d/log")"; exit 1; }
printf 'run=1 attempt=1\n' > "$d/artifacts/central-deployment-$nv"
GH_TOKEN=ghs_x RELEASE_VERSION=0.4.8 nexpect 0 "kept=found" kept
# the release's own kept upload is found too, though artifact.version's (asked after it) has none
mv "$d/artifacts/central-deployment-$nv" "$d/artifacts/central-deployment-0.4.8"
GH_TOKEN=ghs_x RELEASE_VERSION=0.4.8 nexpect 0 "kept=found" kept
mv "$d/artifacts/central-deployment-0.4.8" "$d/artifacts/central-deployment-$nv"
# ... and once, when artifact.version is the release itself
: > "$d/log"; GH_TOKEN=ghs_x RELEASE_VERSION=$nv nexpect 0 "kept=found" kept
[ "$(grep -c '/actions/artifacts?name=central-deployment-' "$d/log")" = 2 ] \
    || { echo "FAILED: natives kept asked more than once for one release: $(cat "$d/log")"; exit 1; }
rm -rf "$d/artifacts"
# the natives.properties that is here is one it reads
real=$here/../native/natives.properties
rm -rf "$d/central"
out=$(NATIVES_PROPERTIES=$real "$here/natives-central.sh" natives check 2>&1) && rc=0 || rc=$?
if grep -q '^artifact\.sha256\.' "$real"; then want=1 text="delete those lines"; else want=0 text="isn't on Maven Central"; fi
[ "$rc" = "$want" ] && [[ $out == *"$text"* ]] || { echo "FAILED: the real natives.properties: $rc $out"; exit 1; }
# artifact.inputs hashes these files' bytes (settings.gradle): a CRLF checkout would fail every build
for f in native/build.sh native/engines.properties native/exports.map native/fornax_engine.h fornax-llama/native/fornax_llama.cpp; do
  [ "$(git -C "$here/.." check-attr eol "$f")" = "$f: eol: lf" ] || { echo "FAILED: $f isn't eol=lf in .gitattributes"; exit 1; }
done
out=$("$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *usage* ]] || { echo "FAILED: an unknown natives: $rc $out"; exit 1; }
# On Actions, /usr/bin/bash alone (central.sh's threat line): a copy of bash at another path, named or first on PATH,
# is refused before even a usage error, through say; /usr/bin/bash, or another bash off Actions, gets to the usage error
mkdir "$d/otherbash"; cp /usr/bin/bash "$d/otherbash/bash"
refused="runs under /usr/bin/bash alone, and this is $d/otherbash/bash"
out=$(GITHUB_ACTIONS=true "$d/otherbash/bash" "$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *"$refused"* ]] || { echo "FAILED: another bash on Actions: $rc $out"; exit 1; }
out=$(PATH="$d/otherbash:$PATH" GITHUB_ACTIONS=true "$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *"$refused"* ]] \
  || { echo "FAILED: another bash first on PATH on Actions: $rc $out"; exit 1; }
# a bash at a path that would make a workflow command, through say's sanitiser: one line, no command of its own
odd="$d/odd"$'\n'"::error::x"   # a bash whose path holds a newline and a workflow command
mkdir "$odd"; cp /usr/bin/bash "$odd/bash"
out=$(GITHUB_ACTIONS=true "$odd/bash" "$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *"bash alone"* && $out != *$'\n'* && $out != *"::error::x"* ]] \
  || { echo "FAILED: a bash at an odd path on Actions: $rc $out"; exit 1; }
out=$(GITHUB_ACTIONS=true /usr/bin/bash "$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *usage* && $out != *"bash alone"* ]] \
  || { echo "FAILED: /usr/bin/bash on Actions: $rc $out"; exit 1; }
out=$("$d/otherbash/bash" "$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
[ "$rc" = 2 ] && [[ $out == *usage* && $out != *"bash alone"* ]] \
  || { echo "FAILED: another bash off Actions: $rc $out"; exit 1; }
# sh natives-central.sh, where sh is dash (as on the runners), or zsh: no $BASH, and refused before the usage error.
# Skipped where the shell is missing, but with FORNAX_TEST_ALL_SHELLS set (as CI sets it, with both installed), failed
for sh in dash zsh; do
  if ! command -v "$sh" > /dev/null; then
    [ -z "${FORNAX_TEST_ALL_SHELLS:-}" ] || { echo "FAILED: no $sh, which FORNAX_TEST_ALL_SHELLS asks for"; exit 1; }
    echo "skipped: no $sh"; continue
  fi
  out=$(GITHUB_ACTIONS=true "$sh" "$here/natives-central.sh" nonsense check 2>&1) && rc=0 || rc=$?
  [ "$rc" = 2 ] && [[ $out != *usage* ]] || { echo "FAILED: $sh on Actions: $rc $out"; exit 1; }
done
echo "natives-central.sh: all pass"
