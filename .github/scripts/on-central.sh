#!/usr/bin/env bash
# on-central.sh <group> <artifact> <version>: is that version's jar on Maven Central?
# Exit 0: it is. 1: it isn't (a plain 404). 2: couldn't tell, because every source throttled us.
#
# repo1 throttles GitHub's runners with 429s, 403s, and even 404s that carry retry-after. Those count as throttled,
# not missing: each try asks repo1, then repo.maven.apache.org (the same repository through another CDN), with
# backoff between tries (retry-after honoured up to 60 s). If both stay throttled, search.maven.org may still say
# it's there; its index lags a new release by hours, so finding none there proves nothing (exit 2).
# ON_CENTRAL_HOSTS (space-separated repository URLs), ON_CENTRAL_SEARCH and ON_CENTRAL_MAX_WAIT override the
# sources and the cap, for tests.
set -uo pipefail
g=$1 a=$2 v=$3
hosts=${ON_CENTRAL_HOSTS:-https://repo1.maven.org/maven2 https://repo.maven.apache.org/maven2}
search=${ON_CENTRAL_SEARCH:-https://search.maven.org}
cap=${ON_CENTRAL_MAX_WAIT:-60}
path="${g//.//}/$a/$v/$a-$v.jar"
wait=5
for try in 1 2 3 4 5; do
  longest=0
  for h in $hosts; do
    head=$(curl -sSI --max-time 30 "$h/$path" 2>/dev/null) || head=""
    code=$(printf '%s\n' "$head" | awk 'toupper($1) ~ /^HTTP/ {c=$2} END {print c+0}')
    ra=$(printf '%s\n' "$head" | tr -d '\r' | awk -F': *' 'tolower($1)=="retry-after" {print $2}' | tail -1)
    case $code in
      200) echo "$a $v is on Maven Central ($h)"; exit 0 ;;
      404) [ -z "$ra" ] && { echo "$a $v isn't on Maven Central ($h: 404)"; exit 1; } ;;
    esac
    echo "$h answered ${code:-nothing}${ra:+ with retry-after $ra}: throttled or unavailable (try $try)" >&2
    [[ $ra =~ ^[0-9]+$ ]] && (( ra > longest )) && longest=$ra
  done
  if (( try < 5 )); then
    s=$wait; (( longest > s )) && s=$longest; (( s > cap )) && s=$cap
    sleep "$s"; wait=$(( wait * 2 ))
  fi
done
n=$(curl -sS --max-time 30 "$search/solrsearch/select?q=g:$g+AND+a:$a+AND+v:$v&rows=1&wt=json" 2>/dev/null \
    | jq -r '.response.numFound // empty' 2>/dev/null)
if [[ $n =~ ^[0-9]+$ ]] && (( n > 0 )); then
  echo "$a $v is on Maven Central (search.maven.org; the repository hosts were throttling)"; exit 0
fi
why="search.maven.org didn't answer"; [ -n "$n" ] && why="search.maven.org has none yet (its index lags new releases)"
echo "couldn't tell whether $a $v is on Maven Central: every repository host throttled every try, and $why"
exit 2
