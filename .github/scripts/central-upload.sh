#!/usr/bin/env bash
# Uploads a release's signed bundle, the zip maven-mirror.sh published to maven.liberation-data.com, to the Maven
# Central Portal as one deployment, published automatically, and waits until the Portal has validated it and is
# publishing it (#923): so Central gets the bytes the release checked and mirrored, not a second signing of them.
#
#   central-upload.sh <signed bundle zip> <version> [<deployment id file>]
#
# - Exit 0 once the deployment is PUBLISHING or PUBLISHED: what is left is Central's sync to repo1.maven.org, which
#   verify-central waits for. Exit 1 when the Portal fails it (its errors are printed) or refuses the upload. Exit 2
#   when it couldn't tell: the Portal kept answering 429 or 5xx, or validation outlasted CENTRAL_UPLOAD_BUDGET seconds
#   (1800). Then run the job again: with the id file below, a re-run waits on the same deployment rather than upload
#   the bundle again.
# - The deployment id is written to <deployment id file> as soon as the Portal gives it; when that file exists already
#   (an earlier attempt's, kept as a run artifact), nothing is uploaded and that deployment is waited on, unless it
#   FAILED, when the bundle is uploaded again.
# - A 429 is waited out as its Retry-After says (else 30 s, doubling), up to 6 times per request, on the same host; so
#   are a 5xx and a dropped connection, except for the upload itself: the Portal may have taken a bundle it answered
#   that way, and a second upload would be a second deployment of the same version. Then it exits 2, saying to look at
#   the Portal's deployments before running the job again.
# - CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD (a Portal user token) are read from the environment and given to
#   curl on its standard input, never on a command line.
#
# CENTRAL_PORTAL_URL (https://central.sonatype.com) and CENTRAL_POLL (seconds between status checks, 15) are for the
# test. Needs curl and jq.
set -uo pipefail

bundle=${1:?usage: central-upload.sh <signed bundle zip> <version> [<deployment id file>]}
version=${2:?usage: central-upload.sh <signed bundle zip> <version> [<deployment id file>]}
id_file=${3:-}
portal=${CENTRAL_PORTAL_URL:-https://central.sonatype.com}
poll=${CENTRAL_POLL:-15}
deadline=$(( $(date +%s) + ${CENTRAL_UPLOAD_BUDGET:-1800} ))
[[ -f "$bundle" ]] || { echo "::error::no $bundle"; exit 1; }
[[ -n "${CENTRAL_PORTAL_USERNAME:-}" && -n "${CENTRAL_PORTAL_PASSWORD:-}" ]] || { echo "::error::CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD must be set."; exit 1; }
bearer=$(printf '%s:%s' "$CENTRAL_PORTAL_USERNAME" "$CENTRAL_PORTAL_PASSWORD" | base64 | tr -d '\n')
unset CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD
[[ -z "${GITHUB_ACTIONS:-}" ]] || echo "::add-mask::$bearer"
tmp=$(mktemp -d); trap 'rm -rf "${tmp:?}"' EXIT

# portal <path> [curl args...]: POSTs to the Portal, the token on curl's stdin; the body in $tmp/body, the status in
# $code. A 429 or 5xx is waited out and asked again (only a 429 when $once is set: the upload); returns 2 when the
# attempts or the budget run out, or the upload's answer leaves it unknown whether the Portal took it.
once=""
portal() {
  local path=$1 try wait=30 retry_after; shift
  for try in 1 2 3 4 5 6 7; do
    code=$(printf 'header = "Authorization: Bearer %s"\n' "$bearer" \
      | curl -sS --config - -X POST -o "$tmp/body" -D "$tmp/headers" -w '%{http_code}' --max-time 600 "$@" "$portal$path") || code=000
    if [[ -n "$once" && $code != 429 && ( $code == 5?? || $code == 000 ) ]]; then
      echo "::error::The Central Portal answered $code to the upload, so it may or may not have taken the bundle: look at the deployments on central.sonatype.com before running the job again (a second upload is a second deployment)"
      return 2
    fi
    case $code in
      429 | 5?? | 000)
        retry_after=$(tr -d '\r' < "$tmp/headers" 2> /dev/null | awk 'tolower($1) == "retry-after:" { print $2 }' | tail -1)
        # in seconds, base 10 ("08" isn't octal); one too long for bash's arithmetic is past any budget
        if [[ "$retry_after" =~ ^[0-9]+$ ]]; then wait=$retry_after; (( ${#wait} > 9 )) || wait=$(( 10#$wait )); fi
        (( ${#wait} <= 9 && $(date +%s) + wait < deadline && try < 7 )) || { echo "::error::The Central Portal answered $code to $path, and kept on; run the job again"; return 2; }
        echo "The Central Portal answered $code to $path (try $try of 7)${retry_after:+ with retry-after $retry_after}: waiting $wait s"
        sleep "$wait"; [[ -n "$retry_after" ]] || wait=$(( wait * 2 ))
        ;;
      *) return 0 ;;
    esac
  done
}

# The deployment's state, into $state ($tmp/body holds the Portal's answer)
status() {
  portal "/api/v1/publisher/status?id=$1" || exit 2
  [[ $code == 200 ]] || { echo "::error::The Central Portal answered $code for deployment $1: $(head -c 500 "$tmp/body")"; exit 1; }
  state=$(jq -r '.deploymentState // empty' "$tmp/body")
  [[ -n "$state" ]] || { echo "::error::The Central Portal's status for $1 has no deploymentState: $(head -c 500 "$tmp/body")"; exit 1; }
}

upload() {
  once=1
  portal "/api/v1/publisher/upload?name=fornax4j-$version&publishingType=AUTOMATIC" -F "bundle=@$bundle;type=application/octet-stream" || exit 2
  once=""
  [[ $code == 201 || $code == 200 ]] || { echo "::error::The Central Portal refused the bundle ($code): $(head -c 1000 "$tmp/body")"; exit 1; }
  id=$(tr -d ' \r\n"' < "$tmp/body")
  [[ "$id" =~ ^[0-9a-fA-F-]{8,}$ ]] || { echo "::error::The Central Portal's answer to the upload isn't a deployment id: $(head -c 300 "$tmp/body")"; exit 1; }
  [[ -z "$id_file" ]] || echo "$id" > "$id_file"
  echo "Uploaded $(basename "$bundle") for Fornax4j $version: deployment $id"
}

id=""
if [[ -n "$id_file" && -s "$id_file" ]]; then
  id=$(tr -d ' \r\n' < "$id_file")
  status "$id"
  if [[ $state == FAILED ]]; then echo "An earlier attempt's deployment $id FAILED: uploading the bundle again."; id=""
  else echo "An earlier attempt uploaded deployment $id ($state): waiting on it, not uploading again."; fi
fi
[[ -n "$id" ]] || upload

while :; do
  status "$id"
  case $state in
    PUBLISHING | PUBLISHED) echo "Deployment $id is $state: Central is publishing Fornax4j $version."; exit 0 ;;
    FAILED)
      echo "::error::The Central Portal failed deployment $id:"
      jq -r '.errors // {} | to_entries[] | "  \(.key): \(.value | if type == "array" then join("; ") else tostring end)"' "$tmp/body" 2> /dev/null | head -50
      exit 1 ;;
    PENDING | VALIDATING | VALIDATED) ;;
    *) echo "::warning::Deployment $id is $state, which this script doesn't know: waiting on it." ;;
  esac
  (( $(date +%s) + poll < deadline )) || { echo "::error::Deployment $id is still $state past this step's budget; run the job again, which waits on it"; exit 2; }
  sleep "$poll"
done
