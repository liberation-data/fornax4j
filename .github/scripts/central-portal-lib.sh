# shellcheck shell=bash disable=SC2154  # $tmp and $deadline are the caller's, set before sourcing (below)
# Sourced, not run: how the release's scripts talk to the Maven Central Portal's Publisher API (central-upload.sh, #923;
# central-portal.sh, #1126). Set before sourcing it: $tmp, a private directory the caller removes on exit, and $deadline,
# the time (date +%s) past which no request waits.
#
# portal_init: makes the Bearer token from CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD (a Portal user token),
#   then unsets them and, on GitHub, masks the token in the log: on stderr, so that a caller capturing the script's
#   stdout to print later can't turn the mask into a line that shows the token. Returns 1, saying so, when either is
#   unset.
# portal <method> <path> [curl args...]: asks the Portal (CENTRAL_PORTAL_URL, https://central.sonatype.com). The token
#   goes to curl on its standard input, never on a command line, so ps doesn't show it; curl is never verbose. The
#   answer's body is in $tmp/body and its status in $code. A 429, 5xx or dropped connection is waited out as Retry-After
#   says (else 30 s, doubling) and asked again, up to 7 tries before $deadline; only a 429 when $once is set (an upload,
#   which the Portal may have taken). Returns 2 when the tries or the time run out, or $once's answer leaves it unknown
#   whether the Portal took it: its message starts with $portal_say ("::error::" unless the caller set it). Each try
#   is cut off at $deadline (and at 10 minutes), so a Portal that stalls can't hold the caller past its budget.
# portal_status <id>: a deployment's state, into $state (POST /api/v1/publisher/status). Returns 2 as portal does, 1
#   when the Portal answered other than 200 or without a deploymentState (a word in capitals: nothing else of the
#   answer is ever printed), saying so after $portal_say.
portal=${CENTRAL_PORTAL_URL:-https://central.sonatype.com}
portal_say=${portal_say-::error::}
once=""
bearer=""

portal_init() {
  [[ -n "${CENTRAL_PORTAL_USERNAME:-}" && -n "${CENTRAL_PORTAL_PASSWORD:-}" ]] \
    || { echo "${portal_say}CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD must be set."; return 1; }
  bearer=$(printf '%s:%s' "$CENTRAL_PORTAL_USERNAME" "$CENTRAL_PORTAL_PASSWORD" | base64 | tr -d '\n')
  unset CENTRAL_PORTAL_USERNAME CENTRAL_PORTAL_PASSWORD
  [[ -z "${GITHUB_ACTIONS:-}" ]] || echo "::add-mask::$bearer" >&2
}

portal() {
  local method=$1 path=$2 try wait=30 retry_after left; shift 2
  for try in 1 2 3 4 5 6 7; do
    # what is left of the budget, at least 1 s (curl's --max-time 0 is no limit) and at most 10 minutes
    left=$(( deadline - $(date +%s) )); (( left >= 1 )) || left=1; (( left <= 600 )) || left=600
    code=$(printf 'header = "Authorization: Bearer %s"\n' "$bearer" \
      | curl -sS --config - -X "$method" -o "$tmp/body" -D "$tmp/headers" -w '%{http_code}' --max-time "$left" "$@" "$portal$path") || code=000
    if [[ -n "$once" && $code != 429 && ( $code == 5?? || $code == 000 ) ]]; then
      echo "${portal_say}The Central Portal answered $code to the upload, so it may or may not have taken the bundle: look at the deployments on central.sonatype.com before running the job again (a second upload is a second deployment)"
      return 2
    fi
    case $code in
      429 | 5?? | 000)
        retry_after=$(tr -d '\r' < "$tmp/headers" 2> /dev/null | awk 'tolower($1) == "retry-after:" { print $2 }' | tail -1)
        # in seconds, base 10 ("08" isn't octal); one too long for bash's arithmetic is past any budget
        if [[ "$retry_after" =~ ^[0-9]+$ ]]; then wait=$retry_after; (( ${#wait} > 9 )) || wait=$(( 10#$wait )); fi
        (( ${#wait} <= 9 && $(date +%s) + wait < deadline && try < 7 )) || { echo "${portal_say}The Central Portal answered $code to $path, and kept on; run the job again"; return 2; }
        echo "The Central Portal answered $code to $path (try $try of 7)${retry_after:+ with retry-after $retry_after}: waiting $wait s"
        sleep "$wait"; [[ -n "$retry_after" ]] || wait=$(( wait * 2 ))
        ;;
      *) return 0 ;;
    esac
  done
}

portal_status() {
  portal POST "/api/v1/publisher/status?id=$1" || return 2
  [[ $code == 200 ]] || { echo "${portal_say}The Central Portal answered $code for deployment $1"; return 1; }
  state=$(jq -r '.deploymentState // empty' "$tmp/body" 2> /dev/null)
  [[ "$state" =~ ^[A-Z_]{1,40}$ ]] || { echo "${portal_say}The Central Portal's status for deployment $1 has no deploymentState"; state=""; return 1; }
}
