#!/usr/bin/env bash
# central-wait.sh: waits until Maven Central serves every file named on stdin, one per line as on-central.sh takes
# them: <group> <artifact> <version> [jar|pom]. For the release, after the upload, before anything resolves from
# Central (#823).
#
# A release appears on Central as one deployment, so while the first file isn't there the rest aren't either: this
# polls only the first missing file, and checks the rest once each after it appears. Between polls it waits 60 s,
# doubling to at most 5 minutes; each probe goes through on-central.sh, which honours Retry-After and keeps to one
# host, and waits no longer than is left. A 429 to the end is "couldn't tell", never "isn't there" (#1126).
# Exit 0 when every file is there; 1 when one still isn't after 30 minutes (a plain 404); 3 when repo1.maven.org kept
# throttling to the end, so whether they are there couldn't be told; 2 on bad input.
#
# CENTRAL_PORTAL_PUBLISHED=true says the Central Portal has published this release (central-portal.sh wait, which
# verify-central runs first). Then a file repo1 still throttles on is taken on the Portal's word, as are those after it,
# which aren't asked about: exit 0. A 404 is still waited out, as repo1 may take a while to serve what the Portal put on
# Central.
# CENTRAL_WAIT_BUDGET, CENTRAL_WAIT_FIRST and CENTRAL_WAIT_MAX (seconds) override those times, and ON_CENTRAL a
# script answering as on-central.sh does, for tests.
set -uo pipefail
here=$(cd "$(dirname "$0")" && pwd)
on_central=${ON_CENTRAL:-$here/on-central.sh}
budget=${CENTRAL_WAIT_BUDGET:-1800}
wait=${CENTRAL_WAIT_FIRST:-60}
cap=${CENTRAL_WAIT_MAX:-300}

files=()
while read -r line || [ -n "$line" ]; do
  [ -z "$line" ] && continue
  read -ra f <<< "$line"
  case ${#f[@]}:${f[3]:-jar} in
    3:jar | 4:jar | 4:pom) files+=("$line") ;;
    *) echo "central-wait.sh: not <group> <artifact> <version> [jar|pom]: $line"; exit 2 ;;
  esac
done
[ "${#files[@]}" -gt 0 ] || { echo "central-wait.sh: no files on stdin"; exit 2; }

deadline=$(( $(date +%s) + budget ))
i=0
while (( i < ${#files[@]} )); do
  read -ra f <<< "${files[i]}"
  # each probe's own waiting, on a throttle, out of what is left: the job's time limit holds
  left=$(( deadline - $(date +%s) ))
  rc=0; (( left > 0 )) || rc=3
  (( rc )) || ON_CENTRAL_BUDGET=$(( left < 300 ? left : 300 )) "$on_central" "${f[@]}" > /dev/null || rc=$?
  case $rc in
    0) i=$(( i + 1 )); continue ;;
    1) why="isn't there yet" ;;
    3) why="wasn't asked about, with no time left" ;;
    *)
      if [ "${CENTRAL_PORTAL_PUBLISHED:-}" = true ]; then
        echo "${f[1]} ${f[2]} couldn't be checked (repo1.maven.org kept us waiting): taking this and the $(( ${#files[@]} - i - 1 )) files after it on the Central Portal's word, which says the release is published"
        echo "All ${#files[@]} files are on Maven Central: $i checked on repo1.maven.org, the rest on the Central Portal's word"
        exit 0
      fi
      why="couldn't be checked (repo1.maven.org kept us waiting)" ;;
  esac
  left=$(( deadline - $(date +%s) ))
  if (( wait > left )); then
    if (( rc == 1 )); then
      echo "::error::${f[1]} ${f[2]} $why, and $(( ${#files[@]} - i )) of ${#files[@]} files are still to check: not all on Maven Central after $(( budget / 60 )) minutes"
      exit 1
    fi
    echo "::error::${f[1]} ${f[2]} $why, and $(( ${#files[@]} - i )) of ${#files[@]} files are still to check: couldn't tell whether they are on Maven Central after $(( budget / 60 )) minutes: repo1.maven.org kept us waiting, which isn't saying they aren't there. Re-run the job"
    exit 3
  fi
  echo "${f[1]} ${f[2]} $why ($i of ${#files[@]} files there); waiting ${wait} s"
  sleep "$wait"
  wait=$(( wait * 2 > cap ? cap : wait * 2 ))
done
echo "All ${#files[@]} files are on Maven Central (repo1.maven.org)"
