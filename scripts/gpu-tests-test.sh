#!/usr/bin/env bash
# gpu-tests.sh's hub_size (#1335), against a curl made up here that prints the headers of a redirect chain as the Hub
# gives them (CRLF, any case): x-linked-size for a file in LFS, whatever its CDN answers to a HEAD; else the final
# answer's content-length; no size when the Hub refuses or curl fails; and HF_TOKEN never on a command line.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'rm -rf "${d:?}"' EXIT
mkdir "$d/bin"
# The fake curl: its arguments to $d/args, the header file it was given (-H @file) to $d/headers, and $d/answer out,
# as curl would with -f (exit 22 when the last answer is an error)
cat > "$d/bin/curl" <<'SH'
#!/usr/bin/env bash
printf '%s\n' "$@" > "$D/args"
: > "$D/headers"
fail=0
while [ $# -gt 0 ]; do
    if [ "$1" = -H ] && [[ $2 == @* ]]; then cat "${2#@}" >> "$D/headers"; fi
    [[ $1 == -[!-]*f* || $1 == --fail ]] && fail=1
    shift
done
[ -e "$D/fail" ] && exit 6
# --fail: an error status last, and curl says nothing more of it and exits 22
[ "$fail" = 1 ] && [ "$(grep '^HTTP/' "$D/answer" | tail -1 | cut -d' ' -f2)" -ge 400 ] && exit 22
sed 's/$/\r/' "$D/answer"
SH
chmod +x "$d/bin/curl"
eval "$(sed -n '/^hub_size() {$/,/^}$/p' "$here/gpu-tests.sh")"
declare -F hub_size > /dev/null || { echo "FAIL: no hub_size in gpu-tests.sh" >&2; exit 1; }
export D=$d PATH="$d/bin:$PATH"
failures=0
check() {   # what, expected size (or - for none), then the answer's lines
    local what=$1 want=$2 got
    shift 2
    printf '%s\n' "$@" > "$d/answer"
    got=$(hub_size org/repo main dir/a.gguf) || got=-
    if [ "$got" = "$want" ]; then echo "ok: $what"; else echo "FAIL: $what: $got, not $want" >&2; failures=$((failures + 1)); fi
}

check "a file in LFS: x-linked-size, not its CDN's content-length" 123456789 \
    'HTTP/2 302' 'Content-Length: 1361' 'X-Linked-Size: 123456789' 'location: https://cdn.example/x' '' \
    'HTTP/2 200' 'content-length: 99' ''
check "a file in LFS whose CDN refuses a HEAD" 123456789 \
    'HTTP/2 302' 'x-linked-size: 123456789' 'location: https://cdn.example/x' '' \
    'HTTP/2 403' 'content-length: 0' ''
check "a file outside LFS, through a redirect: the final content-length, not the redirect's" 2048 \
    'HTTP/2 307' 'content-length: 300' 'location: /api/resolve-cache/x' '' \
    'HTTP/2 200' 'content-length: 2048' ''
check "a final answer without a length: none, not the redirect's" - \
    'HTTP/2 307' 'content-length: 300' 'location: /api/resolve-cache/x' '' \
    'HTTP/2 200' ''
check "a gated file: none" - 'HTTP/2 401' 'content-length: 40' ''
check "a file not there: none" - 'HTTP/2 404' 'content-length: 15' ''
touch "$d/fail"
check "curl failing: none" - 'HTTP/2 200' 'content-length: 5' ''
rm "$d/fail"

# HF_TOKEN in a header file curl reads, never in its arguments
HF_TOKEN=hf_not-a-token check "with a token" 5 'HTTP/2 200' 'content-length: 5' ''
if grep -q hf_not-a-token "$d/args"; then echo "FAIL: the token is on curl's command line" >&2; failures=$((failures + 1)); fi
grep -qx 'Authorization: Bearer hf_not-a-token' "$d/headers" || { echo "FAIL: no Authorization header" >&2; failures=$((failures + 1)); }
grep -qx 'https://huggingface.co/org/repo/resolve/main/dir/a.gguf' "$d/args" || { echo "FAIL: not the resolve URL" >&2; failures=$((failures + 1)); }
check "without a token, no Authorization" 5 'HTTP/2 200' 'content-length: 5' ''
if [ -s "$d/headers" ]; then echo "FAIL: a header file without a token" >&2; failures=$((failures + 1)); fi

(( failures == 0 )) || { echo "$failures failed" >&2; exit 1; }
echo "all passed"
