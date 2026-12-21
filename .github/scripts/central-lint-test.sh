#!/usr/bin/env bash
# central-lint-test.sh [<file>]: holds central.sh (or <file>) to its parse layer (#1126). Everything from outside -- the
# arguments, the environment, stdin, files, and curl's bodies, headers, codes and exits -- may be read only between the
# lines "# --- parse layer: begin" and "# --- parse layer: end", where each parse_* checks it and sets v_* names. Outside
# the layer the lint fails on:
#   positional  $1.. $@ $* $# or shift in top-level code (the script's own arguments; a function's own arguments, which
#               its callers outside the layer give it, are its business)
#   env         a name in capitals other than the harmless shell ones (EPOCHSECONDS, LINENO); ${!name}
#   unset-var   any other name that isn't a v_*, a local the function declared before that line, or a name the globals
#               block (after "# --- globals") sets first, so that none can come from the environment
#   reads       read, mapfile, cat, jq, awk, sed, grep, head, tail, tr, cut, unzip, find, wc, source, eval, env, ...;
#               any input redirection (<, <(, $(<file)); file tests (-e, -f, -d, -s, -L, ...)
#   v-assign    a v_* given anything but literals and other v_* values (or local, or read into)
# and everywhere, the layer included:
#   say         say or cant given anything but literals, v_* values, integers (declared -i), constants (names only ever
#               given literals) or LINENO; no command substitution
# Then the same lint on copies of central.sh with raw uses put in, each of which it must fail, and ones it must pass.
# With <file>, lints that file alone and exits 1 on any finding.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d)
trap 'rm -rf "${d:?}"' EXIT

cat > "$d/lint.py" <<'EOF'
import re, sys

path = sys.argv[1]
src = open(path).read()
found = []

def line_of(off):
    return src.count('\n', 0, off) + 1

def bad(off, rule, msg):
    found.append((line_of(off), rule, msg))

def fatal(msg):
    print('%s: the lint cannot read it: %s' % (path, msg))
    sys.exit(2)

# --- a small lexer: each character's context. C code, D double-quoted text, S single-quoted text, E an escaped
# character, P inside ${...}, A arithmetic, X a comment.
n = len(src)
tag = [' '] * n
stack = [['TOP', 0]]
top_at = set()   # line numbers that start at the top level of code
i = 0
while i < n:
    kind = stack[-1][0]
    c = src[i]
    if i == 0 or src[i - 1] == '\n':
        if len(stack) == 1:
            top_at.add(line_of(i))
    two, three = src[i:i + 2], src[i:i + 3]
    if kind in ('TOP', 'SUB', 'P', 'A'):
        here_tag = {'TOP': 'C', 'SUB': 'C', 'P': 'P', 'A': 'A'}[kind]
        if c == '\\':
            tag[i] = 'E'
            if i + 1 < n: tag[i + 1] = 'E'
            i += 2; continue
        if c == '`':
            fatal('a backtick at line %d' % line_of(i))
        if kind in ('TOP', 'SUB') and c == '#' and (i == 0 or src[i - 1] in ' \t\n;&|('):
            while i < n and src[i] != '\n':
                tag[i] = 'X'; i += 1
            continue
        if kind in ('TOP', 'SUB') and three == '<<<':
            tag[i] = tag[i + 1] = tag[i + 2] = 'C'; i += 3; continue
        if kind in ('TOP', 'SUB') and two == '<<':
            fatal('a heredoc at line %d' % line_of(i))
        if two == "$'":
            tag[i] = tag[i + 1] = 'S'; stack.append(['Q', 0]); i += 2; continue
        if c == "'":
            tag[i] = 'S'; stack.append(['S', 0]); i += 1; continue
        if c == '"':
            tag[i] = 'D'; stack.append(['D', 0]); i += 1; continue
        if three == '$((':
            tag[i] = tag[i + 1] = tag[i + 2] = 'A'; stack.append(['A', 0]); i += 3; continue
        if two == '$(':
            tag[i] = tag[i + 1] = 'C'; stack.append(['SUB', 0]); i += 2; continue
        if two == '${':
            tag[i] = tag[i + 1] = 'P'; stack.append(['P', 0]); i += 2; continue
        if kind in ('TOP', 'SUB') and two == '((':
            tag[i] = tag[i + 1] = 'A'; stack.append(['A', 0]); i += 2; continue
        if kind == 'SUB':
            if c == '(':
                stack[-1][1] += 1
            elif c == ')':
                if stack[-1][1] == 0:
                    tag[i] = 'C'; stack.pop(); i += 1; continue
                stack[-1][1] -= 1
        elif kind == 'P':
            if c == '{':
                stack[-1][1] += 1
            elif c == '}':
                if stack[-1][1] == 0:
                    tag[i] = 'P'; stack.pop(); i += 1; continue
                stack[-1][1] -= 1
        elif kind == 'A':
            if c == '(':
                stack[-1][1] += 1
            elif c == ')':
                if stack[-1][1] == 0 and two == '))':
                    tag[i] = tag[i + 1] = 'A'; stack.pop(); i += 2; continue
                if stack[-1][1] == 0:
                    fatal('an unbalanced ) in arithmetic at line %d' % line_of(i))
                stack[-1][1] -= 1
        tag[i] = here_tag; i += 1; continue
    if kind == 'D':
        if c == '\\':
            tag[i] = 'E'
            if i + 1 < n: tag[i + 1] = 'E'
            i += 2; continue
        if c == '`':
            fatal('a backtick at line %d' % line_of(i))
        if c == '"':
            tag[i] = 'D'; stack.pop(); i += 1; continue
        if three == '$((':
            tag[i] = tag[i + 1] = tag[i + 2] = 'A'; stack.append(['A', 0]); i += 3; continue
        if two == '$(':
            tag[i] = tag[i + 1] = 'C'; stack.append(['SUB', 0]); i += 2; continue
        if two == '${':
            tag[i] = tag[i + 1] = 'P'; stack.append(['P', 0]); i += 2; continue
        tag[i] = 'D'; i += 1; continue
    if kind == 'S':
        tag[i] = 'S'
        if c == "'": stack.pop()
        i += 1; continue
    if kind == 'Q':
        if c == '\\':
            tag[i] = 'S'
            if i + 1 < n: tag[i + 1] = 'S'
            i += 2; continue
        tag[i] = 'S'
        if c == "'": stack.pop()
        i += 1; continue
if len(stack) != 1:
    fatal('quotes or brackets left open at the end')

def stream(keep, other=' '):
    return ''.join(ch if (tag[k] in keep or ch == '\n') else other for k, ch in enumerate(src))
code = ''.join(ch if tag[k] == 'C' else ('_' if tag[k] == 'E' else ('\n' if ch == '\n' else ' ')) for k, ch in enumerate(src))
expand = stream('CDPA')
arith = stream('A')

lines = src.split('\n')
starts = [0]
for ln in lines:
    starts.append(starts[-1] + len(ln) + 1)

def marker(prefix):
    at = [k + 1 for k, ln in enumerate(lines) if ln.startswith(prefix)]
    if len(at) != 1:
        fatal('%d lines start with "%s" (one is needed)' % (len(at), prefix))
    if at[0] not in top_at:
        fatal('"%s" is not at the top level of code' % prefix)
    return at[0]
begin = marker('# --- parse layer: begin')
end = marker('# --- parse layer: end')
glob = marker('# --- globals')
if not glob < begin < end:
    fatal('the globals, the parse layer begin and its end must come in that order')
def in_layer(off):
    return begin <= line_of(off) <= end

# --- functions: name() { at the start of a line, to a } alone at the start of a line (or on the same line)
funcs = []   # (name, first line, last line)
k = 0
while k < len(lines):
    m = re.match(r'([A-Za-z_]\w*)\(\)\s*\{', lines[k])
    if m:
        cl = code[starts[k]:starts[k + 1] - 1].rstrip()
        if cl.endswith('}') and cl.count('{') == cl.count('}'):
            funcs.append((m.group(1), k + 1, k + 1))
        else:
            j = k + 1
            while j < len(lines) and lines[j] != '}':
                if re.match(r'[A-Za-z_]\w*\(\)\s*\{', lines[j]):
                    fatal('a function inside a function at line %d' % (j + 1))
                j += 1
            if j == len(lines):
                fatal('function %s at line %d has no closing } alone at the start of a line' % (m.group(1), k + 1))
            funcs.append((m.group(1), k + 1, j + 1))
            k = j
    elif re.match(r'\s+[A-Za-z_]\w*\(\)\s*\{', lines[k]) or re.match(r'function\s', lines[k].lstrip()):
        fatal('a function defined other than as name() { at the start of a line, at line %d' % (k + 1))
    k += 1
def func_at(ln):
    for f in funcs:
        if f[1] <= ln <= f[2]:
            return f
    return None

for name in ('parse_version', 'parse_coordinate', 'parse_deployment_id', 'parse_portal_published', 'parse_portal_status',
             'parse_github_artifacts', 'parse_repo1_answer', 'parse_settings', 'parse_retry_after'):
    f = [g for g in funcs if g[0] == name]
    if len(f) != 1 or not begin < f[0][1] <= f[0][2] < end:
        bad(0, 'layer', '%s must be defined once, inside the parse layer' % name)
for f in funcs:
    if f[0].startswith('parse_') and not begin < f[1] <= f[2] < end:
        bad(starts[f[1] - 1], 'layer', '%s is a parser outside the parse layer' % f[0])

globals_ = set()
k = glob   # the line after the marker (0-based index glob)
while k < len(lines) and lines[k].strip():
    if func_at(k + 1):
        fatal('the globals block runs into a function')
    seg = code[starts[k]:starts[k + 1]]
    for mm in re.finditer(r'(?:^|\s)([A-Za-z_]\w*)=', seg):
        globals_.add(mm.group(1))
    k += 1
globals_end = k   # last line of the block, 1-based

# --- what is declared: locals (per function, from the line they are declared), integers, the globals block
locals_ = {}   # (function name, variable) -> where it is first declared
ints = set()
for m in re.finditer(r'(?:^|[\s;&|(])(local|declare|typeset)((?:\s+-\w+)*)\s+([^;&|\n]*)', code, re.M):
    ln = line_of(m.start(3))
    names = []
    for tok in m.group(3).split():
        if tok.startswith('$('):
            break
        mm = re.match(r'([A-Za-z_]\w*)(?:=|$)', tok)
        if mm:
            names.append(mm.group(1))
    if 'i' in m.group(2).replace('-', ''):
        ints.update(names)
    f = func_at(ln)
    if m.group(1) == 'local' and f:
        for nm in names:
            locals_.setdefault((f[0], nm), m.start(3))
            if nm.startswith('v_') and not in_layer(m.start(3)):
                bad(m.start(3), 'v-assign', 'local %s: a v_* name outside the parse layer' % nm)
    elif m.group(1) != 'local' and not glob < ln <= globals_end and not in_layer(m.start(3)):
        bad(m.start(3), 'unset-var', '%s outside the globals block' % m.group(1))


# --- assignments: name=value (and for name in words), with the span of the value
def word_end(p):
    if p < n and src[p] == '(' and tag[p] == 'C':
        depth = 0
        while p < n:
            if tag[p] == 'C' and src[p] == '(':
                depth += 1
            elif tag[p] == 'C' and src[p] == ')':
                depth -= 1
                if depth == 0:
                    return p + 1
            p += 1
        return p
    while p < n and not (tag[p] == 'C' and src[p] in ' \t\n;&|)'):
        p += 1
    return p
assigns = []   # (name, offset, value start, value end)
for m in re.finditer(r'(?:(?<=^)|(?<=[\s;&|(]))([A-Za-z_]\w*)(\[[^\]\n]*\])?\+?=', code, re.M):
    assigns.append((m.group(1), m.start(1), m.end(), word_end(m.end())))
for m in re.finditer(r'(?:^|[\s;&|(])for\s+([A-Za-z_]\w*)\s+in\s', code, re.M):
    e = m.end()
    stop = re.compile(r';|\n|\bdo\b').search(code, e)
    assigns.append((m.group(1), m.start(1), e, stop.start() if stop else n))
for m in re.finditer(r'(?:^|[\s;&|(])(?:read|mapfile|readarray)((?:\s+-\w+)*)\s+([A-Za-z_][\w ]*)', code, re.M):
    for nm in m.group(2).split():
        assigns.append((nm, m.start(2), m.start(2), m.start(2) - 1))   # never a literal
for m in re.finditer(r'printf\s+-v\s+([A-Za-z_]\w*)', code):
    assigns.append((m.group(1), m.start(1), m.start(1), m.start(1) - 1))

def literal(a, b):
    if b < a:
        return False
    return not any(src[p] == '$' and tag[p] in 'CDPA' for p in range(a, b))
consts = set(nm for nm, _, _, _ in assigns)
for nm, off, a, b in assigns:
    if not literal(a, b):
        consts.discard(nm)

# --- every expansion: $name ${name...} ${#name} ${!name} $1 $@ ..., arithmetic names, names in subscripts
EXP = re.compile(r'\$(?:\{([#!]?)([A-Za-z_]\w*|[0-9]+|[@*#?$!-])|([A-Za-z_]\w*|[0-9]|[@*#?$!-]))')
reads = []   # (offset, prefix, name)
for m in EXP.finditer(expand):
    if m.group(2) is not None:
        reads.append((m.start(), m.group(1), m.group(2)))
    else:
        reads.append((m.start(), '', m.group(3)))
for m in re.finditer(r'\$\{#?[A-Za-z_]\w*\[([^\]\n]*)\]', expand):
    for mm in re.finditer(r'(?<![\w$#])([A-Za-z_]\w*)', m.group(1)):
        reads.append((m.start(1) + mm.start(1), '', mm.group(1)))
for m in re.finditer(r'(?<![\w$#])([A-Za-z_]\w*)', arith):
    reads.append((m.start(1), '', m.group(1)))

HARMLESS = {'EPOCHSECONDS', 'LINENO'}
for off, prefix, nm in reads:
    if in_layer(off):
        continue
    ln = line_of(off)
    f = func_at(ln)
    if prefix == '!':
        bad(off, 'env', '${!%s}: an indirect read' % nm)
    elif nm in ('?', '!', '$', '-'):
        continue
    elif re.fullmatch(r'[0-9]+|[@*#]', nm) or (prefix == '#' and nm in '@*'):
        if not f:
            bad(off, 'positional', 'the script\'s arguments ($%s) outside the parse layer' % nm)
    elif not re.search('[a-z]', nm):
        if nm not in HARMLESS:
            bad(off, 'env', '$%s: an environment variable outside the parse layer' % nm)
    elif nm.startswith('v_'):
        if nm not in globals_:
            bad(off, 'unset-var', '$%s is not set in the globals block, so it could come from the environment' % nm)
    else:
        if f and (f[0], nm) in locals_ and locals_[(f[0], nm)] < off:
            continue
        if nm in globals_:
            continue
        bad(off, 'unset-var', '$%s is neither a local declared before this line nor set in the globals block' % nm)

# --- commands outside the layer: the first word of each simple command
READERS = {'read', 'mapfile', 'readarray', 'cat', 'tac', 'jq', 'awk', 'gawk', 'sed', 'grep', 'egrep', 'fgrep', 'head',
           'tail', 'tr', 'cut', 'paste', 'sort', 'uniq', 'unzip', 'zipinfo', 'find', 'wc', 'source', '.', 'eval', 'env',
           'printenv', 'xargs', 'tee', 'dd', 'od', 'xxd', 'base64', 'strings', 'python', 'python3', 'perl', 'ruby',
           'node', 'getopts', 'compgen', 'declare', 'typeset', 'export'}
KEYWORDS = {'if', 'then', 'else', 'elif', 'fi', 'do', 'done', 'while', 'until', '!', 'time', 'in', 'esac'}
SEP = re.compile(r'\$\(|&&|\|\||;;|[;&|(){}\n]')
commands = []   # (offset, word)
p = 0
while p < n:
    m = SEP.search(code, p)
    seg_end = m.start() if m else n
    seg = code[p:seg_end]
    q = 0
    while True:
        mm = re.match(r'\s*(\\\n\s*)*', seg[q:]); q += mm.end()
        mm = re.match(r'([^\s]+)', seg[q:])
        if not mm:
            break
        w = mm.group(1)
        if w in KEYWORDS or re.fullmatch(r'[A-Za-z_]\w*(\[[^\]]*\])?\+?=.*', w):
            q += mm.end(); continue
        commands.append((p + q, w))
        break
    if not m:
        break
    p = m.end()
for off, w in commands:
    if in_layer(off):
        continue
    if w in READERS:
        if glob < line_of(off) <= globals_end and w == 'declare':
            continue
        bad(off, 'reads', '%s outside the parse layer' % w)
for m in re.finditer(r'<', code):
    if in_layer(m.start()):
        continue
    if code[m.start():m.start() + 3] == '<<<' or (m.start() >= 1 and code[m.start() - 1] == '<'):
        continue
    bad(m.start(), 'reads', 'an input redirection outside the parse layer')
for m in re.finditer(r'\[\[|\btest\b|(?<![\[\w])\[(?=\s)', code):
    if in_layer(m.start()):
        continue
    stop = code.find('\n', m.start())
    span = code[m.start():stop if stop >= 0 else n]
    close = span.find(']]') if span.startswith('[[') else len(span)
    for mm in re.finditer(r'(?:^|\s)!?\s*-([abcdefghkprsuwxGLNOS])\s', span[:close]):
        bad(m.start() + mm.start(1), 'reads', 'a file test (-%s) outside the parse layer' % mm.group(1))

# --- v_* given values outside the layer: literals and v_* values only
for nm, off, a, b in assigns:
    if not nm.startswith('v_') or in_layer(off):
        continue
    if glob < line_of(off) <= globals_end and literal(a, b):
        continue
    if b < a:
        bad(off, 'v-assign', '%s read or printf -v into outside the parse layer' % nm)
        continue
    if '$(' in code[a:b]:
        bad(off, 'v-assign', '%s given a command\'s output outside the parse layer' % nm)
    for m in EXP.finditer(expand, a, b):
        rn = m.group(2) if m.group(2) is not None else m.group(3)
        if not (rn.startswith('v_') or rn in ints):
            bad(off, 'v-assign', '%s given $%s outside the parse layer' % (nm, rn))

# --- say and cant: literals, v_*, integers, constants, LINENO
def say_ok(prefix, nm):
    if nm.startswith('v_') or nm == 'LINENO':
        return True
    if prefix == '#' and nm.startswith('v_'):
        return True
    return nm in ints or nm in consts
for off, w in commands:
    if w not in ('say', 'cant'):
        continue
    f = func_at(line_of(off))
    if f and f[0] == 'cant':
        continue   # cant hands its own arguments to say; they are checked where cant is called
    m = re.compile(r'&&|\|\||;;|[;|&)\n]').search(code, off)
    stop = m.start() if m else n
    while m and code[m.start()] == '\n' and code[m.start() - 1] == '_' and src[m.start() - 1] == '\\':
        m = re.compile(r'&&|\|\||;;|[;|&)\n]').search(code, m.end()); stop = m.start() if m else n
    if '$(' in code[off:stop]:
        bad(off, 'say', '%s given a command\'s output' % w)
    for o, prefix, nm in reads:
        if off <= o < stop and not say_ok(prefix, nm):
            bad(o, 'say', '%s given $%s, which is not a literal, a v_* value or an integer' % (w, nm))

for ln, rule, msg in sorted(set(found)):
    print('%s:%d: %s: %s' % (path, ln, rule, msg))
sys.exit(1 if found else 0)
EOF
lint() { python3 -I "$d/lint.py" "$1"; }

if (( $# )); then lint "$1"; exit; fi

fail=0
bad() { echo "FAILED: $*"; fail=1; }
central=$here/central.sh
if out=$(lint "$central"); then echo "ok: central.sh keeps to its parse layer"; else bad "central.sh: $out"; fi

# put <line> into a copy of central.sh just after the layer's end (outside it), or with "layer", just before its end
mutate() {
  local where=$1 line=$2
  awk -v line="$line" -v where="$where" '
    where == "layer" && /^# --- parse layer: end/ { print line }
    { print }
    where == "outside" && /^# --- parse layer: end/ { print line }' "$central" > "$d/mutated.sh"
}
# must_fail <rule> <line>: the lint finds <rule> in a copy with <line> outside the layer
must_fail() {
  local out
  mutate outside "$2"
  if out=$(lint "$d/mutated.sh"); then bad "lint passed with: $2"
  elif ! grep -q ": $1: " <<< "$out"; then bad "lint didn't say $1 for: $2 ($out)"
  else echo "ok: fails on $2 -> $(grep ": $1: " <<< "$out" | head -1 | sed 's/^[^:]*://')"; fi
}
must_pass() {
  local out
  mutate "$1" "$2"
  if out=$(lint "$d/mutated.sh"); then echo "ok: passes with $2 ($1)"; else bad "lint failed with $2 ($1): $out"; fi
}

must_fail positional 'echo "$1"'
must_fail positional 'for x in "$@"; do :; done'
must_fail positional 'shift; (( $# > 0 ))'
must_fail env 'x=${GITHUB_REF:-}'
must_fail env 'v_version=$CENTRAL_VERSION'
must_fail env 'y=${!v_cmd}'
must_fail unset-var 'echo "$expect"'
must_fail unset-var 'f() { echo "$sid"; local sid=1; }'
must_fail reads 'read -r line < "$tmp/body"'
must_fail reads 'x=$(< "$tmp/code")'
must_fail reads 'cat "$tmp/headers"'
must_fail reads 'v_result=$(jq -r .published "$tmp/body")'
must_fail reads 'grep -q x "$tmp/headers" && answer yes'
must_fail reads 'while read -r l; do :; done'
must_fail reads '[[ -e $v_state/intent ]] && answer absent'
must_fail reads 'mapfile -t lines < /dev/stdin'
must_fail v-assign 'v_result=$http_exit'
must_fail v-assign 'v_code=$(basename x)'
must_fail v-assign 'f() { local v_result=yes; }'
must_fail say 'say "answered $http_exit"'
must_fail say 'cant "no $kind file"'
must_fail say 'say "bundle $(basename "$v_bundle")"'
# what it must still allow: raw reads inside the layer; a function's own arguments; v_* values, literals and integers
must_pass layer 'x=${GITHUB_REF:-}; y=$(< "$tmp/code"); echo "$1"'
must_pass outside 'f() { echo "$1" "$@"; }'
must_pass outside 'v_what="on $v_artifact $v_version"; say "$v_what: $found of ${#v_ids[@]}, line $LINENO"'
must_pass outside 'deadline=$(( EPOCHSECONDS + v_budget ))'
# and a file it can't read is no pass
printf '#!/usr/bin/env bash\necho "$1"\n' > "$d/nomarkers.sh"
if out=$(lint "$d/nomarkers.sh"); then bad "a file without the layer's markers passed"; else echo "ok: no markers -> $out"; fi

[ "$fail" = 0 ] && echo "central-lint: all pass"
exit $fail
