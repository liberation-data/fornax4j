#!/usr/bin/env bash
# The release workflow's fake-Portal dry run (release.yml's fake_portal input, #1126), played here: for each scenario,
# the stub (fake-central.py) and the Maven Central steps of the *-central jobs, publish and verify-central, in the
# order the workflow runs them, with what a dispatch dry run on GitHub Actions has (GITHUB_ACTIONS=true,
# workflow_dispatch, CENTRAL_DRY_RUN=true, http://127.0.0.1, dummy credentials), each job with a stub of its own and the
# run's dryrun-<run id>- artifacts passed from job to job as upload-artifact and download-artifact would. Budgets are
# seconds rather than minutes. Then fake-central.py verdict on what they did, as fake-portal-verdict runs it: it must
# pass each scenario, and fail when the outcome differs. The *-central jobs are all played with an ONNX Runtime-like
# properties file and jars made here (the real jars are Central's), and post-5xx's re-run as its attempt 2.
# Opens nothing but 127.0.0.1; leaves no process behind.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
fake=$here/fake-central.py
d=$(mktemp -d)
cleanup() {
  local p
  for p in "$d"/stub-*; do [ -d "$p" ] && python3 -I "$fake" stop --dir "$p" 2> /dev/null; done
  rm -rf "${d:?}"
}
trap cleanup EXIT
command -v jq > /dev/null || { echo "fake-central-test.sh needs jq"; exit 1; }
V=1.2.3 RUN=4242 OV=1.29.0-1
failures=0
bad() { echo "FAILED: $*"; failures=$(( failures + 1 )); }

# A properties file and jars like ONNX Runtime's, with their pins: what Central really has, which the stub serves in
# happy and post-5xx (natives-central.sh <natives> mirror fetches the real ones in the workflow)
mkdir -p "$d/central"
for p in linux-x86_64 macos-aarch64; do
  w="$d/work/$p"; lib=libonnxruntime.so; case $p in macos-*) lib=libonnxruntime.dylib ;; esac
  mkdir -p "$w/org/fornax4j/natives/$p" "$w/META-INF/onnxruntime" "$d/central/org/fornax4j/fornax-onnxruntime-$p/$OV"
  printf 'lib %s' "$p" > "$w/org/fornax4j/natives/$p/$lib"
  printf 'ONNX Runtime 1.29.0, built.\nrepository: https://example.invalid/onnxruntime\ncommit: c0ffee\ninputs: 1nputs\n' > "$w/META-INF/onnxruntime/SOURCE.txt"
  (cd "$w" && zip -qr "$d/central/org/fornax4j/fornax-onnxruntime-$p/$OV/fornax-onnxruntime-$p-$OV.jar" .)
done
{
  printf 'version=1.29.0\nsource.repository=https://example.invalid/onnxruntime\nsource.commit=c0ffee\n'
  printf 'platforms=linux-x86_64,macos-aarch64\nartifact.version=%s\nartifact.inputs=1nputs\n' "$OV"
  for p in linux-x86_64 macos-aarch64; do printf 'artifact.sha256.%s=%s\n' "$p" "$(printf 'lib %s' "$p" | sha256sum | cut -d' ' -f1)"; done
} > "$d/onnxruntime.properties"

# what every step has on a dispatch dry run's runner, and what the stub's start puts in GITHUB_ENV (read per job)
unset CENTRAL_PORTAL_URL REPO1_URL CENTRAL_DRY_RUN GH_TOKEN CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD PORTAL_ANSWER KEPT_ANSWER
export GITHUB_ACTIONS=true GITHUB_EVENT_NAME=workflow_dispatch GITHUB_REPOSITORY=org/fornax4j GITHUB_RUN_ID=$RUN \
       GITHUB_API_URL=https://api.github.com NATIVES_PROPERTIES=$d/onnxruntime.properties
export CENTRAL_BACKOFF=1 CENTRAL_BACKOFF_MAX=2 CENTRAL_POLL=1

# job <scenario> <job> <attempt>: a job's stub (started on this run's dryrun- artifacts so far), its env and record
job() {
  J=$2 A=$3 S="$d/stub-$2-$3"
  rm -rf "$S"; mkdir -p "$S/artifacts" "$S/repo" "$d/rt"
  cp -R "$d/run-artifacts/." "$S/artifacts/" 2> /dev/null || true
  case $J:$1 in *-central:happy | *-central:post-5xx) cp -R "$d/central/." "$S/repo/" ;; esac
  GITHUB_ENV="$S/env" python3 -I "$fake" start --dir "$S" --scenario "$1" --version "$V" 2> /dev/null
  export RUNNER_TEMP=$d/rt GITHUB_RUN_ATTEMPT=$A
  # shellcheck disable=SC2046
  export $(cat "$S/env")
  steps='{}' failed=0 timings='[]'
  : > "$S/job.log"
}
# step <id> <name> <always|continue|plain> <command...>: runs it as the workflow's step <id> (named so), appending
# the outcome and outputs to the job's steps context; a failed plain step skips every later step but an always one
step() {
  local id=$1 name=$2 mode=$3 rc=0 outcome t0 t1; shift 3
  if [ "$failed" = 1 ] && [ "$mode" != always ]; then
    steps=$(jq -c --arg id "$id" '.[$id] = {outcome: "skipped", conclusion: "skipped", outputs: {}}' <<< "$steps"); return 0
  fi
  : > "$S/out"; t0=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  GITHUB_OUTPUT="$S/out" "$@" >> "$S/job.log" 2>&1 || rc=$?
  t1=$(date -u +%Y-%m-%dT%H:%M:%SZ)
  echo "exit=$rc" >> "$S/out"
  outcome=success; [ "$rc" = 0 ] || outcome=failure
  steps=$(jq -c --arg id "$id" --arg o "$outcome" --arg c "$([ "$mode" = continue ] && echo success || echo "$outcome")" \
      --rawfile out "$S/out" '.[$id] = {outcome: $o, conclusion: $c,
        outputs: ($out | split("\n") | map(select(test("^[a-z_]+=")) | capture("^(?<k>[a-z_]+)=(?<v>.*)$")) | map({(.k): .v}) | add // {})}' <<< "$steps")
  timings=$(jq -c --arg n "$name" --arg c "$outcome" --arg a "$t0" --arg b "$t1" '. + [{name: $n, conclusion: $c, started_at: $a, completed_at: $b}]' <<< "$timings")
  if [ "$rc" != 0 ] && [ "$mode" = plain ]; then failed=1; fi
}
answer() { jq -r --arg id "$1" --arg k "${2:-answer}" '.[$id].outputs[$k] // ""' <<< "$steps"; }
outcome() { jq -r --arg id "$1" '.[$id].outcome' <<< "$steps"; }
# end <display name>: the stub stopped, the record kept as upload-artifact keeps it, the job's result into needs
end() {
  local status=success
  [ "$failed" = 0 ] || status=failure
  python3 -I "$fake" stop --dir "$S"
  STEPS=$steps python3 -I "$fake" record --dir "$S" --job "$J" --attempt "$A" --status "$status"
  mkdir -p "$d/records/dryrun-$RUN-fake-central-$J-attempt$A"
  cp "$S/record.json" "$S/requests.jsonl" "$d/records/dryrun-$RUN-fake-central-$J-attempt$A/"
  jobs=$(jq -c --arg n "$1" --argjson s "$timings" '.jobs += [{name: $n, steps: $s}]' <<< "$jobs")
  needs=$(jq -c --arg j "$J" --arg r "$status" '.[$j].result = $r' <<< "$needs")
  cat "$S/job.log" >> "$d/log-$J"
  unset CENTRAL_DRY_RUN CENTRAL_PORTAL_URL REPO1_URL FAKE_CENTRAL_URL
}
keep() {   # keep <file> <artifact name>: upload-artifact of one file
  [ -f "$1" ] || return 0
  mkdir -p "$d/run-artifacts/$2"; cp "$1" "$d/run-artifacts/$2/"
}
real_check() { echo "on_central=true" >> "$GITHUB_OUTPUT"; }   # the real check's answer, which Central gives

central_job() {   # central_job <scenario> <job> <display name>
  job "$1" "$2" 1
  step check "Run scripts/natives-central.sh onnxruntime check" plain real_check
  step fake_portal "Ask the fake Central Portal" continue \
      env CENTRAL_PORTAL_USERNAME=dry-user CENTRAL_PORTAL_PASSWORD=dry-pass CENTRAL_BUDGET=4 "$here/../../scripts/natives-central.sh" onnxruntime portal
  step fake_kept "What the fake GitHub says any run kept" continue \
      env GH_TOKEN=dry-gh-token RELEASE_VERSION=$V GITHUB_API_URL="$FAKE_CENTRAL_URL" CENTRAL_BUDGET=4 "$here/../../scripts/natives-central.sh" onnxruntime kept
  step fake_check "Check against the fake Central" continue \
      env PORTAL_ANSWER="$(answer fake_portal)" KEPT_ANSWER="$(answer fake_kept kept)" RELEASE_VERSION=$V CENTRAL_BUDGET=4 \
      "$here/../../scripts/natives-central.sh" onnxruntime check
  needs=$(jq -c --arg j "$2" '.[$j].outputs.on_central = "true"' <<< "$needs")
  end "$3"
}

took() {   # the publish job's "Maven Central took it"
  case "$PREPARED:$PUBLISHED" in
    published:) echo "already published" ;;
    *:publishing | *:published) echo "validated ($PUBLISHED)" ;;
    *) echo "::error::Couldn't tell"; return 1 ;;
  esac
}
publish_job() {   # publish_job <scenario> <attempt>
  job "$1" publish "$2"
  printf 'PK the bundle' > "$d/rt/fornax4j-$V-bundle.zip"
  rm -rf "$d/rt/central"
  step state "What any run kept of this version's upload" plain \
      env GH_TOKEN=dry-gh-token GITHUB_API_URL="$FAKE_CENTRAL_URL" CENTRAL_BUDGET=5 "$here/central.sh" state-fetch "$V" "$d/rt/central"
  step prepare "Is it on Maven Central, or on its way?" plain \
      env CENTRAL_PORTAL_USERNAME=dry-user CENTRAL_PORTAL_PASSWORD=dry-pass CENTRAL_BUDGET=5 "$here/central.sh" prepare "$V" "$d/rt/central"
  local prepared; prepared=$(answer prepare)
  [ "$prepared" != absent ] || keep "$d/rt/central/intent" "dryrun-$RUN-central-deployment-$V"
  if [ "$prepared" = absent ] || [ "$prepared" = deployment ]; then
    step central "Publish to Maven Central" plain \
        env CENTRAL_PORTAL_USERNAME=dry-user CENTRAL_PORTAL_PASSWORD=dry-pass CENTRAL_BUDGET=8 "$here/central.sh" publish "$d/rt/fornax4j-$V-bundle.zip" "$V" "$d/rt/central"
  else
    steps=$(jq -c '.central = {outcome: "skipped", conclusion: "skipped", outputs: {}}' <<< "$steps")
  fi
  [ "$prepared" != absent ] || [ "$(outcome central)" = skipped ] || keep "$d/rt/central/id" "dryrun-$RUN-central-deployment-$V-id"
  step took "Maven Central took it" plain env PREPARED="$prepared" PUBLISHED="$(answer central)" bash -c "$(declare -f took); took"
  end "Publish $V (dry run)"
}
onc() {   # verify-central's "Is it on Maven Central?"
  if [ "$PORTAL" = failed ]; then return 1; elif [ "$SERVED" = served ] || [ "$PORTAL" = published ]; then return 0; else return 1; fi
}
verify_job() {   # verify_job <scenario>
  job "$1" verify-central 1
  printf 'org.fornax4j fornax-bom %s pom\norg.fornax4j fornax-core %s jar\norg.fornax4j fornax-onnxruntime-linux-x86_64 %s jar\n' "$V" "$V" "$OV" > "$d/rt/files"
  rm -rf "$d/rt/central"
  step state "What the publish job kept of its upload" plain \
      env GH_TOKEN=dry-gh-token GITHUB_API_URL="$FAKE_CENTRAL_URL" CENTRAL_BUDGET=5 "$here/central.sh" state-fetch "$V" "$d/rt/central"
  step portal "Ask the Central Portal" continue \
      env CENTRAL_PORTAL_USERNAME=dry-user CENTRAL_PORTAL_PASSWORD=dry-pass CENTRAL_BUDGET=8 "$here/central.sh" await-published "$V" "$d/rt/central"
  step served "Wait for repo1.maven.org" continue env CENTRAL_BUDGET=5 bash -c '"$0" await-served < "$1"' "$here/central.sh" "$d/rt/files"
  step onc "Is it on Maven Central?" plain env PORTAL="$(answer portal)" SERVED="$(answer served)" bash -c "$(declare -f onc); onc"
  end "Resolve $V from Maven Central"
}

# run <scenario>: the whole run, as the workflow orders its jobs, then the verdict
run() {
  local sc=$1 began=$SECONDS
  rm -rf "$d/run-artifacts" "$d/records" "$d"/log-*; mkdir -p "$d/run-artifacts" "$d/records"
  jobs='{"jobs": []}' needs='{}'
  central_job "$sc" natives-central "Natives on Maven Central?"
  central_job "$sc" onnxruntime-central "ONNX Runtime's jars on Maven Central?"
  central_job "$sc" ffmpeg-central "ffmpeg's jars on Maven Central?"
  publish_job "$sc" 1
  if [ "$(jq -r '.publish.result' <<< "$needs")" = success ]; then verify_job "$sc"
  else needs=$(jq -c '."verify-central".result = "skipped"' <<< "$needs"); fi
  printf '%s' "$jobs" > "$d/jobs.json"; printf '%s' "$needs" > "$d/needs.json"
  verdict "$sc" "attempt 1" 0
  if [ "$sc" = post-5xx ]; then
    # Re-run failed jobs: publish's attempt 2 finds attempt 1's intent marker, and sends nothing
    publish_job "$sc" 2
    printf '%s' "$needs" > "$d/needs.json"; jobs='{"jobs": []}'; printf '%s' "$jobs" > "$d/jobs.json"
    ATTEMPT=2 verdict "$sc" "attempt 2" 0
    # ... and the re-run's verdict fails without the re-run's record, or without the publish job's log
    mv "$d/records/dryrun-$RUN-fake-central-publish-attempt2" "$d/held"
    ATTEMPT=2 verdict "$sc" "attempt 2 without its publish record" 1
    mv "$d/held" "$d/records/dryrun-$RUN-fake-central-publish-attempt2"
    mv "$d/log-publish" "$d/log-held"; ATTEMPT=2 verdict "$sc" "attempt 2 without the publish log" 1; mv "$d/log-held" "$d/log-publish"
  fi
  echo "-- $sc: $(( SECONDS - began )) s; the stub's requests: $(cat "$d"/records/*/requests.jsonl | jq -r '.kind + " " + (.code | tostring)' | sort | uniq -c | tr -s ' ' | tr '\n' ',' )"
}
# verdict <scenario> <what> <exit wanted> [<as scenario>]: fake-central.py verdict on the records so far
verdict() {
  local rc=0 log=()
  [ ! -f "$d/log-publish" ] || log=(--log "$d/log-publish")   # as the workflow, which passes it when it got it
  python3 -I "$fake" verdict --scenario "${4:-$1}" --version "$V" --records "$d/records" --needs "$d/needs.json" \
      --jobs "$d/jobs.json" --workflow "$here/../workflows/release.yml" "${log[@]}" --attempt "${ATTEMPT:-1}" --summary "$d/summary" > "$d/verdict.out" 2>&1 || rc=$?
  if [ "$rc" = "$3" ]; then echo "ok: $1, $2: the verdict exits $rc${4:+ as $4}"
  else bad "$1, $2${4:+ as $4}: the verdict exits $rc, wanted $3:"; cat "$d/verdict.out"; fi
}

for sc in throttle post-5xx stall garbage happy; do
  run "$sc"
  [ "$sc" != happy ] || cp "$d/verdict.out" "$d/happy-verdict.out"
  # the same run judged as another scenario differs
  case $sc in
    throttle) verdict throttle "judged as happy" 1 happy ;;
    happy) verdict happy "judged as post-5xx" 1 post-5xx; verdict happy "judged as stall" 1 stall ;;
  esac
done
cat "$d/happy-verdict.out"

# the verdict's own failures: a second upload, a step that ran to its timeout, a missing record
run happy > /dev/null
f=$(ls -d "$d"/records/*-publish-attempt1)
echo '{"method": "POST", "path": "/api/v1/publisher/upload", "kind": "portal-upload", "code": 201, "length": 1}' >> "$f/requests.jsonl"
verdict happy "with a second POST" 1
sed -i '$d' "$f/requests.jsonl"
jq '(.jobs[] | select(.name | startswith("Publish ")) | .steps[] | select(.name == "Is it on Maven Central, or on its way?")) |= (.started_at = "2026-01-01T00:00:00Z" | .completed_at = "2026-01-01T00:07:00Z")' "$d/jobs.json" > "$d/jobs2.json"
mv "$d/jobs2.json" "$d/jobs.json"
verdict happy "with prepare at its 7 minutes" 1
grep -q "Is it on Maven Central, or on its way?: ended by itself within its 7 min" "$d/verdict.out" || bad "the timeout row: $(cat "$d/verdict.out")"
rm -rf "$f"; verdict happy "without publish's record" 1
# ... and a can't tell that never reached the stub (a step that failed on its settings) isn't the scenario's
run throttle > /dev/null
f=$(ls -d "$d"/records/*-natives-central-attempt1); : > "$f/requests.jsonl"
verdict throttle "with natives-central never asking the stub" 1
run throttle > /dev/null
f=$(ls -d "$d"/records/*-publish-attempt1); : > "$f/requests.jsonl"
verdict throttle "with publish never asking the stub" 1
# ... nor, in happy, a check that asked another repo1 than the stub's (it would answer as the real check did)
run happy > /dev/null
f=$(ls -d "$d"/records/*-onnxruntime-central-attempt1); sed -i '/"kind": "repo1"/d' "$f/requests.jsonl"
verdict happy "with onnxruntime-central's check never asking the stub's repo1" 1

# ... nor, in stall, a stub that ended a stall itself (the client's can't tell would then be no stall's)
run stall > /dev/null
f=$(ls -d "$d"/records/*-ffmpeg-central-attempt1); sed -i '/"kind": "stall-end"/d' "$f/requests.jsonl"
verdict stall "with ffmpeg-central's stub never holding a request to the hang-up" 1
run stall > /dev/null
jq '.jobs |= map(select(.name | startswith("Publish ") | not))' "$d/jobs.json" > "$d/jobs2.json"; mv "$d/jobs2.json" "$d/jobs.json"
verdict stall "with publish's steps untimed" 1

# the stall reads and drops what a client sends after its request, rather than spin on it, and logs the hang-up
S="$d/stub-spin"; mkdir -p "$S"
GITHUB_ENV="$S/env" python3 -I "$fake" start --dir "$S" --scenario stall --version "$V" 2> /dev/null
port=$(cat "$S/port") pid=$(cat "$S/pid")
python3 -I -c '
import socket, sys, time
c = socket.create_connection(("127.0.0.1", int(sys.argv[1])))
c.sendall(b"GET /api/v1/publisher/published HTTP/1.1\r\nHost: x\r\n\r\n")
time.sleep(0.5)   # a packet of its own, past what the request reader buffered
c.sendall(b"more bytes after the request")
time.sleep(3)
c.close()' "$port"
cpu=$(awk '{ print $14 + $15 }' "/proc/$pid/stat")   # clock ticks (100 a second) the stub used
sleep 1
python3 -I "$fake" stop --dir "$S"
[ "$cpu" -lt 50 ] || bad "the stall spun on bytes after the request: $cpu ticks of CPU in 3 s"
grep -q '"kind": "stall-end", "code": "hung up"' "$S/requests.jsonl" || bad "the stall's hang-up wasn't logged: $(cat "$S/requests.jsonl")"

# release.yml's record steps hand fake-central.py record the job's status (an env name bash can read)
wf=$here/../workflows/release.yml n=$(grep -c 'fake-central.py record ' "$here/../workflows/release.yml")
[ "$n" = 5 ] && [ "$(grep -c 'fake-central.py record .* --status "\$JOB_STATUS"$' "$wf")" = "$n" ] \
  && [ "$(grep -cxE ' +JOB_STATUS: \$\{\{ job\.status \}\}' "$wf")" = "$n" ] \
  || bad "a record step in release.yml doesn't pass JOB_STATUS as the status"

# the stub listens on 127.0.0.1 alone, and nothing of it is left running
! pgrep -f "$d/stub-" > /dev/null || bad "a stub is still running"
[ "$(grep -c 'HTTPServer(' "$fake")" = 1 ] && grep -q "HTTPServer(('127.0.0.1', 0)" "$fake" && ! grep -qE '\.bind\(|socket\.socket\(' "$fake" \
  || bad "the stub may listen beyond 127.0.0.1"
[ "$failures" = 0 ] && echo "fake-central: all pass"
exit $(( failures > 0 ))
