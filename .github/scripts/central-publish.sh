#!/usr/bin/env bash
# The release's "Publish to Maven Central" step: central-upload.sh, unless Central has this version already (#823,
# #1126).
#
#   central-publish.sh <signed bundle zip> <version> <deployment id file>
#
# - With a deployment id in <deployment id file> (an earlier attempt's, kept as central-deployment-<version>): no probe.
#   central-upload.sh waits on that deployment and never uploads a second time (only again after it FAILED), so
#   whether repo1.maven.org serves the version yet changes nothing; asking it would only let a throttle stop the step.
# - Without one: is fornax-core at this version on Maven Central (on-central.sh: the Central Portal first, with the
#   publish token, then repo1 with backoff for up to 20 minutes)? There: a re-run after an upload that went through, so
#   nothing is uploaded and verify-central goes on (exit 0). Not there: central-upload.sh. Couldn't tell: exit 2
#   without uploading, as a guess either way could fail the release (a second deployment) or upload it twice.
#
# Exits as central-upload.sh does otherwise. ON_CENTRAL and CENTRAL_UPLOAD (scripts answering as on-central.sh and
# central-upload.sh do) are for the test; ON_CENTRAL_BUDGET, ON_CENTRAL_TRIES and ON_CENTRAL_MAX_WAIT pass to the probe.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
bundle=${1:?usage: central-publish.sh <signed bundle zip> <version> <deployment id file>}
version=${2:?usage: central-publish.sh <signed bundle zip> <version> <deployment id file>}
id_file=${3:?usage: central-publish.sh <signed bundle zip> <version> <deployment id file>}

if [[ -s "$id_file" ]]; then
  echo "An earlier attempt uploaded deployment $(tr -d ' \r\n' < "$id_file"): not asking whether Fornax4j $version is on Maven Central; central-upload.sh waits on that deployment and doesn't upload again"
else
  rc=0
  ON_CENTRAL_BUDGET=${ON_CENTRAL_BUDGET:-1200} ON_CENTRAL_TRIES=${ON_CENTRAL_TRIES:-30} ON_CENTRAL_MAX_WAIT=${ON_CENTRAL_MAX_WAIT:-180} \
    "${ON_CENTRAL:-$here/on-central.sh}" org.fornax4j fornax-core "$version" || rc=$?
  case $rc in
    0) echo "::notice::Fornax4j $version is already on Maven Central; not uploading it again"; exit 0 ;;
    1) ;;
    *) echo "::error::Couldn't tell whether Fornax4j $version is on Maven Central (neither the Central Portal nor repo1.maven.org answered), so nothing was uploaded. Re-run the job"; exit 2 ;;
  esac
fi
mkdir -p "$(dirname "$id_file")" || exit 1
exec "${CENTRAL_UPLOAD:-$here/central-upload.sh}" "$bundle" "$version" "$id_file"
