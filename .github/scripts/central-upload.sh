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
#   FAILED, when the bundle is uploaded again. A file that holds no id (blank, or garbled) stops it: exit 1.
# - A 429 is waited out as its Retry-After says (else 30 s, doubling), up to 6 times per request, on the same host; so
#   are a 5xx and a dropped connection, except for the upload itself: the Portal may have taken a bundle it answered
#   that way, and a second upload would be a second deployment of the same version. Then it exits 2, saying to look at
#   the Portal's deployments before running the job again.
# - CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD (a Portal user token) are read from the environment and given to
#   curl on its standard input, never on a command line (central-portal-lib.sh, which central-portal.sh shares).
# - Never prints the token or a Portal answer's body: only the HTTP status, the deployment id and state, and a FAILED
#   deployment's validation errors (each line cut to 300 characters).
#
# CENTRAL_PORTAL_URL (https://central.sonatype.com) and CENTRAL_POLL (seconds between status checks, 15) are for the
# test. Needs curl and jq.
set -uo pipefail

bundle=${1:?usage: central-upload.sh <signed bundle zip> <version> [<deployment id file>]}
version=${2:?usage: central-upload.sh <signed bundle zip> <version> [<deployment id file>]}
id_file=${3:-}
poll=${CENTRAL_POLL:-15}
deadline=$(( $(date +%s) + ${CENTRAL_UPLOAD_BUDGET:-1800} ))
[[ -f "$bundle" ]] || { echo "::error::no $bundle"; exit 1; }
tmp=$(mktemp -d); trap 'rm -rf "${tmp:?}"' EXIT
# the token and portal <method> <path> [curl args...], shared with central-portal.sh
# shellcheck source-path=SCRIPTDIR source=central-portal-lib.sh
. "$(dirname "$0")/central-portal-lib.sh"
portal_init || exit 1

# The deployment's state, into $state ($tmp/body holds the Portal's answer); exits 1 on an answer without one, 2 when
# the Portal kept on
status() { portal_status "$1" || exit; }

upload() {
  once=1
  portal POST "/api/v1/publisher/upload?name=fornax4j-$version&publishingType=AUTOMATIC" -F "bundle=@$bundle;type=application/octet-stream" || exit 2
  once=""
  [[ $code == 201 || $code == 200 ]] || { echo "::error::The Central Portal refused the bundle ($code)"; exit 1; }
  id=$(tr -d ' \r\n"' < "$tmp/body")
  [[ "$id" =~ ^[0-9a-fA-F-]{8,}$ ]] || { echo "::error::The Central Portal's answer to the upload isn't a deployment id"; exit 1; }
  [[ -z "$id_file" ]] || echo "$id" > "$id_file"
  echo "Uploaded $(basename "$bundle") for Fornax4j $version: deployment $id"
}

id=""
if [[ -n "$id_file" && -s "$id_file" ]]; then
  id=$(tr -d ' \r\n' < "$id_file")
  # not an id (the file blank or garbled): stop, rather than ask the Portal about it or upload a second deployment
  [[ "$id" =~ ^[0-9a-fA-F-]{8,}$ ]] || { echo "::error::$id_file doesn't hold a deployment id: look at the deployments on central.sonatype.com"; exit 1; }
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
      jq -r '.errors // {} | to_entries[] | "  \(.key): \(.value | if type == "array" then join("; ") else tostring end)"' "$tmp/body" 2> /dev/null | head -50 | cut -c 1-300
      exit 1 ;;
    PENDING | VALIDATING | VALIDATED) ;;
    *) echo "::warning::Deployment $id is $state, which this script doesn't know: waiting on it." ;;
  esac
  (( $(date +%s) + poll < deadline )) || { echo "::error::Deployment $id is still $state past this step's budget; run the job again, which waits on it"; exit 2; }
  sleep "$poll"
done
