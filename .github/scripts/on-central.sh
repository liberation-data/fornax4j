#!/usr/bin/env bash
# on-central.sh <group> <artifact> <version> [jar|pom]: is that version's jar (or POM, for an artifact that is only a
# POM) on Maven Central?
# Exit 0: it is. 1: it isn't (the Portal says so, or a plain 404). 2: couldn't tell, because Central kept us waiting past
# the limits below (or a file type other than jar or pom). Each answer says who gave it: the Portal or repo1.
#
# With the release's publish token in the environment (CENTRAL_PORTAL_USERNAME and CENTRAL_PORTAL_PASSWORD), the Central
# Portal is asked first whether that version is published (central-portal.sh published, #1126): it answers yes or no
# without going through repo1.maven.org's CDN, which throttles GitHub's runners for long stretches. Only when it can't
# tell is repo1 asked.
#
# repo1: one HEAD request a try. Central throttles GitHub's runners with 429s, and sometimes 503s, 403s or 404s
# that carry retry-after: those mean wait, so the next try goes to the same host after Retry-After when it is given,
# else after a backoff doubling from 5 s to at most 60 s. Never another host or route to repo1's files instead.
# At most 8 tries and 5 minutes of waiting in all; a Retry-After longer than what is left gives up at once rather
# than ask early. A 429 is never "isn't there": throttled to the end is exit 2.
# ON_CENTRAL_BUDGET (the waiting in all), ON_CENTRAL_TRIES and ON_CENTRAL_MAX_WAIT (the longest backoff) let a caller
# wait longer (natives-central.sh and the publish step: 20 minutes, gaps up to 3 minutes), or pass on what is left of a
# budget it shares among several probes. ON_CENTRAL_HOST (a repository URL) and ON_CENTRAL_PORTAL (a script answering as
# central-portal.sh published does) are for tests.
set -uo pipefail
g=$1 a=$2 v=$3 ext=${4:-jar}
case $ext in jar | pom) ;; *) echo "on-central.sh: no file type $ext: jar or pom" >&2; exit 2 ;; esac
host=${ON_CENTRAL_HOST:-https://repo1.maven.org/maven2}
cap=${ON_CENTRAL_MAX_WAIT:-60}
budget=${ON_CENTRAL_BUDGET:-300}
tries=${ON_CENTRAL_TRIES:-8}
# not numbers: bash would stop at the first sum with exit 1, "isn't there", so couldn't tell instead
[[ "$cap$budget$tries" =~ ^[0-9]+$ ]] || { echo "on-central.sh: ON_CENTRAL_MAX_WAIT, ON_CENTRAL_BUDGET and ON_CENTRAL_TRIES are seconds and a count" >&2; exit 2; }
if [[ -n "${CENTRAL_PORTAL_USERNAME:-}" && -n "${CENTRAL_PORTAL_PASSWORD:-}" ]]; then
  # its stdout only: its stderr (the token's ::add-mask::, curl's errors) goes to the log as it comes, never into $said
  rc=0; said=$("${ON_CENTRAL_PORTAL:-$(dirname "$0")/central-portal.sh}" published "$g" "$a" "$v") || rc=$?
  case $rc in
    0) echo "$a $v is on Maven Central (the Central Portal says it is published)"; exit 0 ;;
    1) echo "$a $v isn't on Maven Central (the Central Portal says it isn't published)"; exit 1 ;;
  esac
  echo "The Central Portal couldn't tell whether $a $v is published (${said//$'\n'/; }): asking repo1.maven.org" >&2
fi
path="${g//.//}/$a/$v/$a-$v.$ext"
backoff=5 waited=0
for (( try = 1; try <= tries; try++ )); do
  head=$(curl -sSI --max-time 30 "$host/$path" 2>/dev/null) || head=""
  code=$(printf '%s\n' "$head" | awk 'toupper($1) ~ /^HTTP/ {c=$2} END {print c+0}')
  ra=$(printf '%s\n' "$head" | tr -d '\r' | awk -F': *' 'tolower($1)=="retry-after" {print $2}' | tail -1)
  case $code in
    200) echo "$a $v is on Maven Central (repo1.maven.org)"; exit 0 ;;
    404) [ -z "$ra" ] && { echo "$a $v isn't on Maven Central (a 404 from repo1.maven.org)"; exit 1; } ;;
  esac
  echo "repo1.maven.org answered ${code/#0/nothing}${ra:+ with retry-after $ra} (try $try of $tries)" >&2
  (( try < tries )) || break
  # a Retry-After in seconds as base 10 ("08" isn't octal); one too long for bash's arithmetic is past any budget
  if [[ $ra =~ ^[0-9]+$ ]]; then s=$ra; why="repo1.maven.org asked for"; (( ${#s} > 9 )) || s=$(( 10#$s ))
  else s=$backoff; why="the backoff wants"; (( s > cap )) && s=$cap; backoff=$(( backoff * 2 )); fi
  if (( ${#s} > 9 || s > budget - waited )); then
    echo "$why ${s} s more, past the ${budget} s this waits in all" >&2; break
  fi
  sleep "$s"; waited=$(( waited + s ))
done
echo "couldn't tell whether $a $v is on Maven Central: repo1.maven.org kept us waiting (${waited} s, $try tries), which isn't saying it's not there"
exit 2
