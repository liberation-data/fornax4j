#!/usr/bin/env bash
# central-lint-test.sh [<file>]: holds central.sh (or <file>) to its parse layer (#1126). A lint of bash by regular
# expressions can't be a proof: it is a strong guard, which a reviewer still reads past. What it reads it reads
# strictly, and a file in a form it doesn't know (a heredoc, a backtick, a function defined any way but name() { at the
# start of a line, markers missing or out of order) fails it as unreadable rather than passing.
# Everything from outside -- the arguments, the environment, stdin, files, and curl's bodies, headers, codes and exits --
# may be read only between the lines "# --- parse layer: begin" and "# --- parse layer: end", where each parse_* checks
# it and sets v_* names, and in the prologue ("# --- prologue: begin" to "# --- prologue: end"), the clean re-exec,
# which may only choose what to export and run itself again (shopt, set, [[, for, export, unset, compgen, exec, exit).
# Outside the layer the lint fails on:
#   positional  $1.. $@ $* $# or shift in top-level code (the script's own arguments; a function's own arguments, which
#               its callers outside the layer give it, are its business)
#   env         a name in capitals other than the harmless shell ones (EPOCHSECONDS, LINENO, BASH_LINENO); ${!name}
#   unset-var   any other name that isn't a v_*, a local the function declared before that line, or a name the globals
#               block (after "# --- globals") sets first, so that none can come from the environment
#   global      a name given a value that isn't a v_* or a declared local (raw holders such as http_exit live only in
#               locals inside layer functions); in the layer's own top-level code, anything but a literal constant
#   globals     (everywhere) a name in the globals block that isn't a v_*
#   reads       read, mapfile, cat, jq, awk, sed, grep, head, tail, tr, cut, unzip, find, wc, source, eval, env, ...;
#               any input redirection (<, <(, $(<file)); file tests (-e, -f, -d, -s, -L, ...)
#   v-assign    a v_* given anything but literals, other v_* values, integers or $! (or local, or read into), and
#               arithmetic that assigns one: (( v_x = ... )), +=, ++, --
#   nameref     local -n, declare -n, typeset -n
#   let         let
#   layer-call  a call of a function the layer defines, or of any parse_*, but the one dispatcher, ask
#   indirect    command, builtin, source, ., eval, exec, enable, coproc, or a command named by a quote, a backslash or an
#               expansion ("curl", \curl, $v_cmd)
#   network     curl, wget, nc, socat, ssh, openssl, git, ... and /dev/tcp, /dev/udp
#   glob        an unquoted * or ? in a word with a path or an expansion ("$v_tmp"/*), but in [[ ]] and case patterns
# and everywhere, the layer included:
#   say         say or cant given anything but literals, v_* values, integers (declared -i), constants (names only ever
#               given literals) or LINENO; no command substitution
#   trap        trap given anything but the name of a function defined in the file (no code in a string)
#   output      printf or echo to stdout outside say and answer (to a file, into a pipe, or printf -v, they may), and any
#               >&2, >&1, /dev/stderr, /dev/stdout, /dev/fd/N outside them
#   shell-state IFS set (but IFS= read), local IFS, shopt, alias, unalias, set +... but set +x: outside the prologue
#   prologue    any other command in the prologue, or a function there
# Then the same lint on copies of central.sh with raw uses put in, each of which it must fail, and ones it must pass.
# Last, that every workflow runs central.sh and natives-central.sh only as /usr/bin/bash <script>, and on bad lines.
# With <file>, lints that file alone and exits 1 on any finding (2 when it can't read the file).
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
pro_b = marker('# --- prologue: begin')
pro_e = marker('# --- prologue: end')
begin = marker('# --- parse layer: begin')
end = marker('# --- parse layer: end')
glob = marker('# --- globals')
if not pro_b < pro_e < glob < begin < end:
    fatal('the prologue, the globals, the parse layer begin and its end must come in that order')
def in_pro(off):
    return pro_b <= line_of(off) <= pro_e
def in_layer(off):
    # the prologue reads the environment too (to choose what to export), and is held to its own rule (below)
    return begin <= line_of(off) <= end or in_pro(off)
def in_parse_layer(off):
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
# any other way of defining a function is refused: name () {, name() (, function name, or one after other code
for m in re.finditer(r'(?<![\w$:.-])([A-Za-z_][\w:.-]*)\s*\(\s*\)', code):
    ln = line_of(m.start())
    if not re.match(r'([A-Za-z_]\w*)\(\)\s*\{', lines[ln - 1]) or m.start() != starts[ln - 1]:
        fatal('unrecognised function syntax at line %d (only name() { at the start of a line)' % ln)
for m in re.finditer(r'(?:^|[\s;&|(])function\s', code, re.M):
    fatal('unrecognised function syntax at line %d (the function keyword)' % line_of(m.start()))
def func_at(ln):
    for f in funcs:
        if f[1] <= ln <= f[2]:
            return f
    return None

for name in ('parse_version', 'parse_coordinate', 'parse_deployment_id', 'parse_portal_published', 'parse_portal_status',
             'parse_github_artifacts', 'parse_repo1_answer', 'parse_settings', 'parse_retry_after', 'http', 'ask', 'read_small'):
    f = [g for g in funcs if g[0] == name]
    if len(f) != 1 or not begin < f[0][1] <= f[0][2] < end:
        bad(0, 'layer', '%s must be defined once, inside the parse layer' % name)
for f in funcs:
    if f[0].startswith('parse_') and not begin < f[1] <= f[2] < end:
        bad(starts[f[1] - 1], 'layer', '%s is a parser outside the parse layer' % f[0])
    if pro_b <= f[1] <= pro_e:
        bad(starts[f[1] - 1], 'prologue', 'a function in the prologue')
layer_funcs = set(f[0] for f in funcs if begin < f[1] <= f[2] < end)
DISPATCH = 'ask'   # the one layer function code outside the layer may call

globals_ = set()
k = glob   # the line after the marker (0-based index glob)
while k < len(lines) and lines[k].strip():
    if func_at(k + 1):
        fatal('the globals block runs into a function')
    seg = code[starts[k]:starts[k + 1]]
    for mm in re.finditer(r'(?:^|\s)([A-Za-z_]\w*)=', seg):
        globals_.add(mm.group(1))
        if not mm.group(1).startswith('v_'):
            bad(starts[k] + mm.start(1), 'globals', '%s in the globals block: it holds v_* names only, so no raw value has a global' % mm.group(1))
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
    if 'n' in m.group(2).replace('-', '') and not in_layer(m.start(3)):
        bad(m.start(3), 'nameref', '%s -n: a nameref outside the parse layer' % m.group(1))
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

HARMLESS = {'EPOCHSECONDS', 'LINENO', 'BASH_LINENO'}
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
# code2: code, with what a quote, an escape or ${...} makes kept as markers (\x02 quoted, \x01 escaped, \x03 ${...}),
# so a command name given quoted, escaped or as an expansion shows
code2 = ''.join(ch if tag[k] == 'C' else ('\n' if ch == '\n' else
                {'E': '\x01', 'D': '\x02', 'S': '\x02', 'P': '\x03'}.get(tag[k], ' ')) for k, ch in enumerate(src))
dbl = []   # the spans of [[ ... ]]: no commands in them
for m in re.finditer(r'\[\[', code):
    e = code.find(']]', m.start())
    dbl.append((m.start(), e if e >= 0 else n))
def in_dbl(o):
    return any(a < o <= b for a, b in dbl)
def in_arith(o):   # a ${...} inside (( )) or $(( )): the char before it, spaces skipped, is arithmetic
    k = o - 1
    while k >= 0 and src[k] in ' \t':
        k -= 1
    return k >= 0 and tag[k] == 'A'
commands = []   # (offset, word, the rest of the simple command, where it ends)
cmd_words = []  # (offset, word as code2 has it, is a case pattern)
p = 0
prev = None
while p < n:
    m = SEP.search(code, p)
    seg_end = m.start() if m else n
    seg = code2[p:seg_end]
    # a case pattern: text up to a ) that no $( or ( opened
    pattern = bool(m) and code[m.start()] == ')' and prev not in ('$(', '(')
    q = 0
    inside_quotes = p > 0 and tag[p - 1] in 'DS'   # a line end inside a quoted string separates nothing
    while not in_dbl(p) and not inside_quotes:
        mm = re.match(r'[ \t]*(\x01\n[ \t]*)*', seg[q:]); q += mm.end()
        mm = re.match(r'([^\s]+)', seg[q:])
        if not mm:
            break
        w = mm.group(1)
        if w in KEYWORDS or re.fullmatch(r'[A-Za-z_]\w*(\[[^\]]*\])?\+?=.*', w):
            q += mm.end(); continue
        if re.fullmatch(r'[0-9]*[<>].*', w):   # a redirection first
            q += mm.end()
            mm2 = re.match(r'\s*[^\s]+', seg[q:])
            if mm2: q += mm2.end()
            continue
        if w[0] == '\x03' and in_arith(p + q):
            break
        cmd_words.append((p + q, w, pattern))
        if not pattern:
            commands.append((p + q, re.sub(r'[\x01\x02\x03]', '', w) if w[0] not in '\x01\x02\x03$' else w, seg[q:], seg_end))
        break
    if not m:
        break
    prev = code[m.start():m.end()]
    p = m.end()
for off, w, rest, se in commands:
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
        if not (rn.startswith('v_') or rn in ints or rn == '!'):   # $!: the pid of a job this script started
            bad(off, 'v-assign', '%s given $%s outside the parse layer' % (nm, rn))
    for m in re.finditer(r'(?<![\w$#])([A-Za-z_]\w*)', arith[a:b]):
        rn = m.group(1)
        if not (rn.startswith('v_') or rn in ints or rn in HARMLESS):
            bad(off, 'v-assign', '%s given %s in arithmetic outside the parse layer' % (nm, rn))

# --- rules that close the ways around the ones above (#1126 review) ---------------------------------------------------
def outside(off):
    return not in_layer(off)
def fn_name(off):
    f = func_at(line_of(off))
    return f[0] if f else None

# global: outside the layer, a name given a value is a v_* or a local its function declared; in the layer's top-level
# code, anything else is a constant (a literal)
for nm, off, a, b in assigns:
    if in_pro(off) or nm.startswith('v_') or nm == 'IFS':
        continue
    f = func_at(line_of(off))
    if f and (f[0], nm) in locals_ and locals_[(f[0], nm)] <= off:
        continue
    if in_parse_layer(off):
        if f or literal(a, b):
            continue
        bad(off, 'global', '%s: a raw value in a global (only a literal constant may be one in the layer)' % nm)
    else:
        bad(off, 'global', '%s: a global that isn\'t a v_* (or a local not declared before), outside the parse layer' % nm)

# arithmetic that assigns a v_* outside the layer: (( v_x = ... )), +=, ++, --
for m in re.finditer(r'\b(v_\w+)\s*(\[[^\]]*\])?\s*(?:(?:[-+*/%&|^]|<<|>>)?=(?!=)|\+\+|--)|(?:\+\+|--)\s*(v_\w+)', arith):
    if outside(m.start()):
        bad(m.start(), 'v-assign', '%s assigned in arithmetic outside the parse layer' % (m.group(1) or m.group(3)))

NET = {'curl', 'wget', 'nc', 'ncat', 'netcat', 'socat', 'ssh', 'scp', 'sftp', 'rsync', 'telnet', 'ftp', 'openssl', 'http',
       'aria2c', 'gh', 'git', 'dig', 'nslookup', 'host'}
INDIRECT = {'command', 'builtin', 'source', '.', 'eval', 'exec', 'enable', 'let', 'coproc'}
PRO_OK = {'{', '}', 'set', 'shopt', '[[', 'export', 'unset', 'exec', 'exit', 'compgen', 'for', 'case'}
func_names = set(f[0] for f in funcs)
for off, w, rest, se in commands:
    words = rest.split()
    if in_pro(off):
        if w not in PRO_OK:
            bad(off, 'prologue', '%s in the prologue, which may only choose what to export and run itself again' % w)
        continue
    if outside(off):
        if w in layer_funcs and w != DISPATCH or (w.startswith('parse_') and w not in layer_funcs):
            bad(off, 'layer-call', '%s called outside the parse layer, which is reached through %s alone' % (w, DISPATCH))
        if w == 'let':
            bad(off, 'let', 'let outside the parse layer')
        elif w in INDIRECT:
            bad(off, 'indirect', '%s outside the parse layer' % w)
        elif w[0] in '\x01\x02\x03$':
            bad(off, 'indirect', 'a command named by a quote, an escape or an expansion, outside the parse layer')
        if w in NET:
            bad(off, 'network', '%s outside the parse layer' % w)
    # trap: a named function, never code in a string
    if w == 'trap':
        arg = words[1] if len(words) > 1 else ''
        if not (arg == '-' or (re.fullmatch(r'[A-Za-z_]\w*', arg) and arg in func_names)):
            bad(off, 'trap', 'trap given code, not the name of a function defined here')
    # the shell's state: IFS, shopt, alias, set +..., but set +x (xtrace off) and the prologue's
    if w in ('shopt', 'alias', 'unalias'):
        bad(off, 'shell-state', '%s outside the prologue' % w)
    if w == 'set' and any(x.startswith('+') and x != '+x' for x in words[1:]):
        bad(off, 'shell-state', 'set +... (other than +x) outside the prologue')
    # stdout and stderr: say and answer alone. printf and echo elsewhere write to a file (or printf -v)
    if w in ('printf', 'echo') and fn_name(off) not in ('say', 'answer'):
        tail = code2[off:se]
        eol = code2.find('\n', off)
        to_file = (re.search(r'(?<![0-9&])>>?\s*[^\s&]', tail) or (code[se:se + 1] == '|' and code[se:se + 2] != '||')
                   or re.search(r'\}\s*>>?\s*[^\s&]', code2[off:eol if eol >= 0 else n]))
        if not (w == 'printf' and len(words) > 1 and words[1] == '-v') and not to_file:
            bad(off, 'output', '%s to stdout outside say and answer' % w)
for nm, off, a, b in assigns:
    if nm == 'IFS' and not in_pro(off):
        if code[b:b + 1] in (' ', '\t') and re.match(r'\s+read\b', code[b:]) and a == b:
            continue   # IFS= read: the one documented use
        bad(off, 'shell-state', 'IFS set outside the prologue (but IFS= read)')
for (fn, nm), off in locals_.items():
    if nm == 'IFS':
        bad(off, 'shell-state', 'local IFS')
# output redirections to stdout or stderr outside say and answer
for m in re.finditer(r'(?<![0-9])>&\s*[12]\b|\b1>&\s*2\b|>\s*/dev/(?:stderr|stdout|tty|fd/[0-9])|/proc/self/fd', code):
    if not in_pro(m.start()) and fn_name(m.start()) not in ('say', 'answer'):
        bad(m.start(), 'output', 'a write to stdout or stderr outside say and answer')
for m in re.finditer(r'/dev/(?:tcp|udp)/', src):
    if outside(m.start()):
        bad(m.start(), 'network', '/dev/tcp or /dev/udp outside the parse layer')
# globs outside the layer: a word with an unquoted * or ? and a path or an expansion (a temp dir's files), but in
# [[ ]] and case patterns
for m in re.finditer(r'[^\s;&|()<>]+', code2):
    o = m.start()
    if not outside(o) or in_dbl(o):
        continue
    w = m.group(0)
    globby = any(code2[o + k] in '*?' and tag[o + k] == 'C' and src[o + k - 1] != '$' for k in range(len(w)))
    if globby and re.search(r'[/\x02\x03$]', w):
        if any(off == o and pat for off, _, pat in cmd_words):
            continue
        ln = line_of(o)
        if re.match(r'\s*[^\s]*\)', code2[o:]) and re.search(r'\bin\s*$|;;\s*$|^\s*$', code2[starts[ln - 1]:o]):
            continue   # a case pattern
        bad(o, 'glob', 'a glob outside the parse layer')

# --- say and cant: literals, v_*, integers, constants, LINENO
def say_ok(prefix, nm):
    if nm.startswith('v_') or nm == 'LINENO':
        return True
    if prefix == '#' and nm.startswith('v_'):
        return True
    return nm in ints or nm in consts
for off, w, rest, se in commands:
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

# put <line> into a copy of central.sh: just after the layer's end (outside it), with "layer" just before its end,
# with "globals" just after the globals marker, with "prologue" just before the prologue's end
mutate() {
  local where=$1 line=$2
  # through the environment, which awk takes as it is (-v would read \c and \n as escapes)
  line=$line where=$where awk '
    BEGIN { line = ENVIRON["line"]; where = ENVIRON["where"] }
    where == "layer" && /^# --- parse layer: end/ { print line }
    where == "prologue" && /^# --- prologue: end/ { print line }
    { print }
    where == "outside" && /^# --- parse layer: end/ { print line }
    where == "globals" && /^# --- globals/ { print line }' "$central" > "$d/mutated.sh"
}
# must_fail <rule> <line> [<where>]: the lint finds <rule> in a copy with <line> outside the layer (or <where>)
must_fail() {
  local out
  mutate "${3:-outside}" "$2"
  if out=$(lint "$d/mutated.sh"); then bad "lint passed with: $2"
  elif ! grep -q ": $1: " <<< "$out"; then bad "lint didn't say $1 for: $2 ($out)"
  else echo "ok: fails on $2 -> $(grep ": $1: " <<< "$out" | head -1 | sed 's/^[^:]*://')"; fi
}
must_pass() {
  local out
  mutate "$1" "$2"
  if out=$(lint "$d/mutated.sh"); then echo "ok: passes with $2 ($1)"; else bad "lint failed with $2 ($1): $out"; fi
}
# must_refuse <line>: a copy with <line> outside the layer is a file the lint can't read (exit 2), never a pass
must_refuse() {
  local out rc=0
  mutate outside "$1"
  out=$(lint "$d/mutated.sh") || rc=$?
  if [ "$rc" = 2 ]; then echo "ok: refuses $1 -> ${out#*: }"; else bad "lint didn't refuse ($rc): $1 ($out)"; fi
}

must_fail positional 'echo "$1" > "$v_tmp/x"'
must_fail positional 'for v_x in "$@"; do :; done'
must_fail positional 'shift; (( $# > 0 ))'
must_fail env 'v_x=${GITHUB_REF:-}'
must_fail env 'v_version=$CENTRAL_VERSION'
must_fail env 'v_y=${!v_cmd}'
must_fail unset-var 'say "$expect"'
must_fail unset-var 'f() { say "$sid"; local sid=1; }'
must_fail reads 'read -r line < "$v_tmp/body"'
must_fail reads 'v_x=$(< "$v_tmp/code")'
must_fail reads 'cat "$v_tmp/headers"'
must_fail reads 'v_result=$(jq -r .published "$v_tmp/body")'
must_fail reads 'grep -q x "$v_tmp/headers" && answer yes'
must_fail reads 'while read -r l; do :; done'
must_fail reads '[[ -e $v_state/intent ]] && answer absent'
must_fail reads 'mapfile -t lines < /dev/stdin'
must_fail v-assign 'v_result=$http_exit'
must_fail v-assign 'v_code=$(basename x)'
must_fail v-assign 'f() { local v_result=yes; }'
must_fail say 'say "answered $http_exit"'
must_fail say 'cant "no $kind file"'
must_fail say 'say "bundle $(basename "$v_bundle")"'
# raw holders: a global that isn't a v_*, set or read outside the layer, or in the globals block
must_fail global 'http_exit=$v_crc'
must_fail global 'kind=intent'
must_fail global 'for kind in intent id; do :; done'
must_fail global 'f() { printf -v raw %s "$v_x"; }'
must_fail unset-var '[[ $http_exit == 0 ]] && answer yes'
must_fail globals 'http_exit=99' globals
must_fail global 'raw=$(< "$v_tmp/body")' layer
# namerefs, let, and arithmetic that sets a v_*
must_fail nameref 'f() { local -n r=v_result; r=yes; }'
must_fail nameref 'declare -n r=v_result'
must_fail nameref 'typeset -n r=v_code'
must_fail let 'let v_found=1'
must_fail v-assign '(( v_found = 5 ))'
must_fail v-assign '(( v_found++ ))'
must_fail v-assign '(( v_found += v_crc ))'
must_fail v-assign 'v_found=$(( raw + 1 ))'
# the layer through its dispatcher alone
must_fail layer-call 'parse_portal_published 0'
must_fail layer-call 'http 60 GET "$v_portal_url"'
must_fail layer-call 'read_small v_x "$v_file" 10'
must_fail layer-call 'parse_args x'
must_fail layer-call 'parse_anything x'
# commands by another name
must_fail indirect 'command curl -s x'
must_fail indirect 'builtin read x'
must_fail indirect '\curl -s x'
must_fail indirect '"curl" -s x'
must_fail indirect 'source "$v_file"'
must_fail indirect '. "$v_file"'
must_fail indirect 'eval "$v_cmd"'
must_fail indirect '"$v_cmd" x'
must_fail indirect '$v_cmd x'
must_fail indirect 'exec 3< "$v_file"'
# trap: a named function only
must_fail trap "trap 'say x' EXIT"
must_fail trap 'trap "$v_cmd" ERR'
must_fail trap 'trap no_such_function EXIT'
must_fail trap "trap 'curl x' TERM" layer
# stdout and stderr: say and answer alone
must_fail output 'echo "$v_result" >&2'
must_fail output "printf '%s\n' \"\$v_code\""
must_fail output 'echo done'
must_fail output "printf x > /dev/stderr"
must_fail output 'f() { echo "$v_id" 1>&2; }' layer
# the network: the layer's alone
must_fail network 'curl -s https://example.invalid'
must_fail network 'wget -q x'
must_fail network 'printf x > /dev/tcp/127.0.0.1/80'
# globs over the temp dirs
must_fail glob 'rm -f -- "$v_tmp"/*.cfg'
must_fail glob 'mv -- $v_state/? /x'
must_fail glob 'for v_x in "$v_tmp"/*; do :; done'
# the shell's state
must_fail shell-state 'IFS=,'
must_fail shell-state 'shopt -s nocasematch'
must_fail shell-state 'alias curl=x'
must_fail shell-state 'set +e'
must_fail shell-state 'set +o pipefail'
must_fail shell-state 'f() { local IFS=:; }'
must_fail shell-state 'IFS=, read -ra v_ids <<< "$v_x"' layer
# the prologue may only choose what to export and run itself again
must_fail prologue 'curl -s x' prologue
must_fail prologue 'f() { :; }' prologue
# function syntax the lint doesn't know: the file is refused
must_refuse 'f () { :; }'
must_refuse 'f() ( : )'
must_refuse 'function f { :; }'
must_refuse 'v_x=1; g() { :; }'
# what it must still allow: raw reads inside the layer's functions; a function's own arguments; v_* values, literals and
# integers; printf to a file; trap of a function; set +x; IFS= read in the layer
must_pass layer 'parse_extra() { local x=${GITHUB_REF:-} y; y=$(< "$v_tmp/code"); v_x=$1$x$y; }'
must_pass outside 'f() { local a=$1; [[ $a == "$2" && $# == 2 ]] && answer yes; }'
must_pass outside 'v_what="on $v_artifact $v_version"; say "$v_what: $v_found of ${#v_ids[@]}, line $LINENO"'
must_pass outside 'v_deadline=$(( EPOCHSECONDS + v_budget ))'
must_pass outside "printf '%s\n' \"\$v_mark\" > \"\$v_state/intent\""
must_pass outside 'trap on_exit EXIT'
must_pass outside '{ set +x; } 2> /dev/null'
must_pass outside 'case $v_result in yes) answer yes ;; *) ;; esac'
must_pass layer 'parse_more() { local l; IFS= read -r l; v_x=$l; }'
# and a file it can't read is no pass
printf '#!/usr/bin/env bash\necho "$1"\n' > "$d/nomarkers.sh"
if out=$(lint "$d/nomarkers.sh"); then bad "a file without the layer's markers passed"; else echo "ok: no markers -> $out"; fi

# Every workflow step that runs central.sh or natives-central.sh runs it as /usr/bin/bash <script>, so a bash earlier on
# PATH can't stand in (central.sh's threat line). wf_bad <dir> prints each line of <dir>'s workflows that names either
# script any other way, once comments (whole-line, or from " #" on), path filters ("- <path>" alone on a line) and
# lines that run shellcheck and nothing else are set aside. /usr/bin/bash counts only as a word of its own, so
# $X/usr/bin/bash doesn't. It reads strictly: any other mention fails, an echo of the name included.
wf_bad() {
  awk '{ l = $0; sub(/(^|[[:space:]])#.*/, "", l)
    if (l ~ /^[[:space:]]*- [^[:space:]]+[[:space:]]*$/ || l ~ /^[[:space:]]*(- )?(run: )?shellcheck [^;&|`$]*$/) next
    gsub(/(^|[[:space:];&|(`])\/usr\/bin\/bash (\.github\/scripts\/central|scripts\/natives-central)\.sh( |$)/, "", l)
    if (l ~ /(^|[^[:alnum:]_])(natives-)?central\.sh/) print FILENAME ":" FNR ": " $0 }' "$1"/.github/workflows/*.y*ml
}
wf=$(wf_bad "$(cd "$here/../.." && pwd)")
[ -z "$wf" ] && echo "ok: every workflow step runs central.sh and natives-central.sh through /usr/bin/bash" \
  || bad "workflow lines run central.sh or natives-central.sh without /usr/bin/bash: $wf"
# wf_must <fail|pass> <file> <line>: a workflow <file> of just <line> is one wf_bad prints (fail) or passes
wf_must() {
  rm -rf "$d/wf"; mkdir -p "$d/wf/.github/workflows"; printf '%s\n' "$3" > "$d/wf/.github/workflows/$2"
  local out; out=$(wf_bad "$d/wf")
  case $1:$out in
    fail:|pass:?*) bad "workflow check didn't $1 on $2: $3 ($out)" ;;
    *) echo "ok: workflow check: $1 on $3" ;;
  esac
}
wf_must fail a.yml '      - run: scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: bash .github/scripts/central.sh exists org.fornax4j fornax-cli "$V"'
wf_must fail a.yml '          ./scripts/natives-central.sh ffmpeg check'
wf_must fail a.yml '          pins=$(scripts/natives-central.sh natives pins "$RUNNER_TEMP/m2")'
wf_must fail a.yml '          exec scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: ${{ github.workspace }}/scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: env X=1 scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: /usr/bin/bash -c true; scripts/natives-central.sh natives check'
wf_must fail a.yml 'run: /usr/bin/bash scripts/natives-central.sh natives check; scripts/natives-central.sh x'
wf_must fail a.yml '        run: /usr/bin/bash scripts/natives-central.sh.bak natives check'
wf_must fail a.yml '        run: echo "scripts/natives-central.sh"'
wf_must fail a.yml '        run: $D/usr/bin/bash scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: ./x/usr/bin/bash .github/scripts/central.sh exists org.fornax4j fornax-cli "$V"'
wf_must fail a.yml '        run: /usr/bin/bashx scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: shellcheck scripts/natives-central.sh; scripts/natives-central.sh natives check'
wf_must fail a.yml '        run: shellcheck scripts/natives-central.sh && scripts/natives-central.sh natives check'
wf_must fail a.yaml '      - run: scripts/natives-central.sh natives check'
wf_must fail a.yml $'      - run: |\n          set -e\n          scripts/natives-central.sh natives check'
wf_must pass a.yml '      - run: /usr/bin/bash scripts/natives-central.sh natives check'
wf_must pass a.yml '          pins=$(/usr/bin/bash scripts/natives-central.sh natives pins "$RUNNER_TEMP/m2")'
wf_must pass a.yml '        run: set -e; /usr/bin/bash scripts/natives-central.sh natives check'
wf_must pass a.yml '      - scripts/natives-central.sh'
wf_must pass a.yml '# them at artifact.version (scripts/natives-central.sh, RELEASING.md)'
wf_must pass a.yml '      # .github/scripts/central.sh does each step'
wf_must pass a.yml '  run: /usr/bin/bash scripts/natives-central.sh natives check  # not scripts/natives-central.sh'
wf_must pass a.yml '          shellcheck -S warning -x scripts/natives-central.sh scripts/natives-central-test.sh'

[ "$fail" = 0 ] && echo "central-lint: all pass"
exit $fail
