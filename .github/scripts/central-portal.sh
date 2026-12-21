#!/usr/bin/env bash
# Asks the Maven Central Portal, with the release's publish token, whether Central has published a release, so that a
# check needn't go through repo1.maven.org, whose CDN answers GitHub's runners 429 for long stretches (#1126).
#
#   central-portal.sh published <group> <artifact> <version>
#     Has the Portal published that component? GET /api/v1/publisher/published. Exit 0: yes. 1: no. 2: couldn't tell
#     (no token, the Portal kept answering 429 or 5xx, or an answer it couldn't read).
#   central-portal.sh wait <group> <artifact> <version> [<deployment id file>]
#     Waits until it has. With a deployment id in the file (the publish job's, kept as central-deployment-<version>):
#     until that deployment is PUBLISHED (POST /api/v1/publisher/status). Without one: until the component is
#     published. Exit 0 once it is; 1 when the deployment FAILED; 2 when it couldn't tell, or it still wasn't published
#     after CENTRAL_PORTAL_BUDGET seconds.
#
# The Portal's PUBLISHED means it has put the files on Maven Central; repo1.maven.org may still take a little while to
# serve them, and that is what a build resolves from.
#
# Never prints the token or the Portal's answers: only the state read from them (PUBLISHED, published or not) and the
# HTTP status. CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD (a Portal user token) are read from the environment
# and given to curl on its standard input (central-portal-lib.sh, shared with central-upload.sh).
#
# CENTRAL_PORTAL_BUDGET (seconds: 120 for published, 1500 for wait), CENTRAL_POLL (seconds between asks while waiting,
# 30) and CENTRAL_PORTAL_URL are for the release's steps and the test. Needs curl and jq.
set -uo pipefail
usage="usage: central-portal.sh published <group> <artifact> <version> | wait <group> <artifact> <version> [<deployment id file>]"
mode=${1:-} g=${2:-} a=${3:-} v=${4:-} id_file=${5:-}
case $mode in published | wait) ;; *) echo "$usage"; exit 2 ;; esac
[[ -n "$g" && -n "$a" && -n "$v" ]] || { echo "$usage"; exit 2; }
if [[ $mode == published ]]; then budget=${CENTRAL_PORTAL_BUDGET:-120}; else budget=${CENTRAL_PORTAL_BUDGET:-1500}; fi
poll=${CENTRAL_POLL:-30}
# not numbers: bash would stop at the first sum with exit 1, "not published", so couldn't tell instead
[[ "$budget$poll" =~ ^[0-9]+$ ]] || { echo "CENTRAL_PORTAL_BUDGET and CENTRAL_POLL are seconds"; exit 2; }
deadline=$(( $(date +%s) + budget ))
tmp=$(mktemp -d) || exit 2; trap 'rm -rf "${tmp:?}"' EXIT
# couldn't tell is a fallback to repo1.maven.org, not an error: the caller says what it makes of it
portal_say=""
# shellcheck source-path=SCRIPTDIR source=central-portal-lib.sh
. "$(dirname "$0")/central-portal-lib.sh"
portal_init || exit 2
uri() { jq -rn --arg s "$1" '$s | @uri'; }

# whether the component is published: 0 yes, 1 no, 2 couldn't tell
published() {
  local answer
  portal GET "/api/v1/publisher/published?namespace=$(uri "$g")&name=$(uri "$a")&version=$(uri "$v")" || return 2
  [[ $code == 200 ]] || { echo "The Central Portal answered $code to whether $a $v is published"; return 2; }
  answer=$(jq -r 'if type == "object" and (.published | type) == "boolean" then .published else "unreadable" end' "$tmp/body" 2> /dev/null)
  case $answer in
    true) echo "The Central Portal says $a $v is published"; return 0 ;;
    false) echo "The Central Portal says $a $v isn't published"; return 1 ;;
    *) echo "The Central Portal's answer to whether $a $v is published has no published: true or false"; return 2 ;;
  esac
}

if [[ $mode == published ]]; then published; exit; fi

id=""
[[ -z "$id_file" || ! -s "$id_file" ]] || id=$(tr -d ' \r\n' < "$id_file")
[[ -z "$id" || "$id" =~ ^[0-9a-fA-F-]{8,}$ ]] || { echo "$id_file doesn't hold a deployment id"; exit 2; }
while :; do
  if [[ -n "$id" ]]; then
    # its state, or couldn't tell (any answer but a state, as for published)
    portal_status "$id" || exit 2
    case $state in
      PUBLISHED) echo "The Central Portal says deployment $id (Fornax4j $v) is PUBLISHED"; exit 0 ;;
      FAILED) echo "::error::The Central Portal says deployment $id (Fornax4j $v) FAILED"; exit 1 ;;
    esac
    now="deployment $id is $state"
  else
    rc=0; said=$(published) || rc=$?
    case $rc in
      0) echo "$said"; exit 0 ;;
      1) now="$a $v isn't published yet" ;;
      *) echo "$said"; exit 2 ;;
    esac
  fi
  (( $(date +%s) + poll < deadline )) || { echo "The Central Portal says $now, after $(( budget / 60 )) minutes: couldn't tell when it will be"; exit 2; }
  echo "The Central Portal says $now: asking again in $poll s"
  sleep "$poll"
done
