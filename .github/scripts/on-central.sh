#!/usr/bin/env bash
# on-central.sh <group> <artifact> <version> [jar|pom]: is that version's jar (or POM, for an artifact that is only a
# POM) on Maven Central?
# Exit 0: it is. 1: it isn't (a plain 404). 2: couldn't tell, because Central kept us waiting past the limits below
# (or a file type other than jar or pom).
#
# One HEAD request to repo1 a try. Central throttles GitHub's runners with 429s, and sometimes 503s, 403s or 404s
# that carry retry-after: those mean wait, so the next try goes to the same host after Retry-After when it is given,
# else after a backoff doubling from 5 s to at most 60 s. Never another host or route to the same service instead.
# At most 8 tries and 5 minutes of waiting in all; a Retry-After longer than what is left gives up at once rather
# than ask early.
# ON_CENTRAL_BUDGET (the waiting in all) lets a caller that shares one budget among several probes pass on what is
# left of it. ON_CENTRAL_HOST (a repository URL) and ON_CENTRAL_MAX_WAIT (the longest backoff) are for tests.
set -uo pipefail
g=$1 a=$2 v=$3 ext=${4:-jar}
case $ext in jar | pom) ;; *) echo "on-central.sh: no file type $ext: jar or pom" >&2; exit 2 ;; esac
host=${ON_CENTRAL_HOST:-https://repo1.maven.org/maven2}
cap=${ON_CENTRAL_MAX_WAIT:-60}
budget=${ON_CENTRAL_BUDGET:-300}
tries=8
path="${g//.//}/$a/$v/$a-$v.$ext"
backoff=5 waited=0
for (( try = 1; try <= tries; try++ )); do
  head=$(curl -sSI --max-time 30 "$host/$path" 2>/dev/null) || head=""
  code=$(printf '%s\n' "$head" | awk 'toupper($1) ~ /^HTTP/ {c=$2} END {print c+0}')
  ra=$(printf '%s\n' "$head" | tr -d '\r' | awk -F': *' 'tolower($1)=="retry-after" {print $2}' | tail -1)
  case $code in
    200) echo "$a $v is on Maven Central"; exit 0 ;;
    404) [ -z "$ra" ] && { echo "$a $v isn't on Maven Central (404)"; exit 1; } ;;
  esac
  echo "Maven Central answered ${code/#0/nothing}${ra:+ with retry-after $ra} (try $try of $tries)" >&2
  (( try < tries )) || break
  # a Retry-After in seconds as base 10 ("08" isn't octal); one too long for bash's arithmetic is past any budget
  if [[ $ra =~ ^[0-9]+$ ]]; then s=$ra; why="Maven Central asked for"; (( ${#s} > 9 )) || s=$(( 10#$s ))
  else s=$backoff; why="the backoff wants"; (( s > cap )) && s=$cap; backoff=$(( backoff * 2 )); fi
  if (( ${#s} > 9 || s > budget - waited )); then
    echo "$why ${s} s more, past the ${budget} s this waits in all" >&2; break
  fi
  sleep "$s"; waited=$(( waited + s ))
done
echo "couldn't tell whether $a $v is on Maven Central: it kept us waiting (${waited} s, $try tries)"
exit 2
