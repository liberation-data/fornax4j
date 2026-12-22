#!/usr/bin/env python3
"""secrets-scope.py [--list | <workflows dir>]: fails when a workflow job reads a release-environment secret outside the
`release` environment (#1170).

The secrets in ENV_ONLY live in the `release` environment alone, so a job that isn't in it gets them empty, and a job
that reads one there either needs the environment (and a maintainer's approval) or shouldn't have it. This catches a
mistake in a pull request; it is no boundary against one written to get past it (a pull request can change this file
too). The boundary is the environment itself: its branch policy and its required reviewer.

Each workflow is parsed as YAML (yaml.safe_load), so anchors, aliases, merge keys, quoting and comments are read as
GitHub reads them. A job is in the environment when its `environment` (a string, or a mapping's `name`) has the word
`release` in it, in any case: so `release`, and an expression such as release.yml's
`${{ needs.version.outputs.dry_run != 'true' && 'release' || '' }}`, whose job is in the environment on a real release
only. A conditional environment counts as in, but such a job runs outside it on a dry run (environment secrets
empty, a repository copy not, while one exists): so each read there must keep a dry run off the secret (#1171). Its
step's `if:` is `env.DRY_RUN != 'true'`, or joins it to the rest with && and no ||, or the read is written
`env.DRY_RUN != 'true' && secrets.<NAME> || ''`.

A read is `secrets.<NAME>` in any string of the job, any case. Anywhere in a workflow, these fail too: a read outside
any job (a workflow-level env), `secrets: inherit` (every secret the caller can see, handed to a reusable workflow), and
`secrets` in an expression other than `secrets.<NAME>` (`secrets['...']`, `toJSON(secrets)`): a name this can't see.

Exit 0 all in scope, 1 a read out of scope or a workflow it can't read (each named), 2 no workflows, no PyYAML or a
usage error.
--list prints ENV_ONLY, one a line.
"""
import os
import re
import sys

# One line each: a secret moved into the `release` environment
ENV_ONLY = [
    "CENTRAL_PORTAL_USERNAME",
    "CENTRAL_PORTAL_PASSWORD",
    "SIGNING_KEY",
    "SIGNING_PASSWORD",
]

READ = re.compile(r"secrets\s*\.\s*([A-Za-z_][A-Za-z0-9_]*)", re.IGNORECASE)
# an expression's text: a '...' literal may hold }} (format('{{{0}}}', ...)), which doesn't end it
EXPR = re.compile(r"\$\{\{((?:'[^']*'|[^'}]|\}(?!\}))*)\}\}")
# `secrets` not followed by .<name>: secrets['x'], toJSON(secrets), secrets alone
OPAQUE = re.compile(r"(?<![A-Za-z0-9_.])secrets(?!\s*\.\s*[A-Za-z_])", re.IGNORECASE)
RELEASE = re.compile(r"(?<![a-z0-9_-])release(?![a-z0-9_-])")
# a dry run's guard, env.DRY_RUN != 'true': a term of a step's `if:` (guards), or just before the read, as
# `env.DRY_RUN != 'true' && secrets.<NAME> || ...`, the guard starting an operand: after ${{, (, a comma, && or || (after
# ! or ==, `!env.DRY_RUN != 'true'` and `'x' == env.DRY_RUN != 'true'` are true on a dry run too)
NOT_DRY = re.compile(r"env\s*\.\s*DRY_RUN\s*!=\s*'true'", re.IGNORECASE)
GUARD_BEFORE = re.compile(r"(?:\$\{\{|[(,]|&&|\|\|)\s*env\s*\.\s*DRY_RUN\s*!=\s*'true'\s*&&\s*$", re.IGNORECASE)
# an expression's tokens: '...' literals, && and ||, parentheses, and the text between
TOKEN = re.compile(r"'[^']*'|&&|\|\||[()]|[^'()&|]+|[&|]")


def strings(node, key=None):
    """Every string in node, keys included, each with the mapping key it sits under (None for keys, list items keep
    their list's key)."""
    if isinstance(node, str):
        yield key, node
    elif isinstance(node, dict):
        for k, v in node.items():
            if isinstance(k, str):
                yield None, k
            yield from strings(v, k if isinstance(k, str) else key)
    elif isinstance(node, list):
        for v in node:
            yield from strings(v, key)


def problems_in(node, where):
    """The reads of ENV_ONLY in node (first seen first, once each), and the errors any node may have."""
    reads, errors = [], []
    for key, s in strings(node):
        for m in READ.finditer(s):
            n = m.group(1).upper()
            if n in ENV_ONLY and n not in reads:
                reads.append(n)
        # an `if:` is an expression without ${{ }}
        exprs = [m.group(1) for m in EXPR.finditer(s)] + ([s] if key == "if" else [])
        if any(OPAQUE.search(e) for e in exprs):
            errors.append(f"{where} reads secrets in a form this check can't follow (secrets[...] or toJSON(secrets)): name the secret")
        if key == "secrets" and s.strip().lower() == "inherit":
            errors.append(f"{where}: secrets: inherit")
    return reads, errors


def in_release(job):
    env = job.get("environment")
    if isinstance(env, dict):
        env = env.get("name")
    return isinstance(env, str) and RELEASE.search(env.lower()) is not None


def guards(cond):
    """Whether a step's `if:` keeps a dry run out: env.DRY_RUN != 'true' is the whole of it, or one of its &&-joined
    terms, and no || joins it to the rest (in `a || b` either lets the step run; one inside parentheses is the term's)."""
    m = EXPR.fullmatch(cond.strip())
    if not m and "${{" in cond:   # text around a ${{ }} makes the if: a string, true whatever it says
        return False
    terms, cur, depth = [], "", 0
    for t in TOKEN.findall(m.group(1) if m else cond):
        depth += (t == "(") - (t == ")")
        if depth == 0 and t == "||":
            return False
        if depth == 0 and t == "&&":
            terms.append(cur)
            cur = ""
        else:
            cur += t
    return any(NOT_DRY.fullmatch(t.strip()) for t in terms + [cur])


def unguarded_in_dry_run(name, job):
    """A job whose environment is an expression is in it on some runs only: release.yml's publish job is in it on a real
    release, and outside it, with environment secrets empty, on a dry run. So each read there must keep a dry run off
    the secret (and off a repository copy while one exists): its step's `if:` is env.DRY_RUN != 'true' or &&-joins it
    (guards), or the read itself is written env.DRY_RUN != 'true' && secrets.<NAME> || ''. The errors for each read
    that isn't."""
    env = job.get("environment")
    if isinstance(env, dict):
        env = env.get("name")
    if not (isinstance(env, str) and "${{" in env):
        return []
    errors = []
    steps = job.get("steps") if isinstance(job.get("steps"), list) else []
    parts = [(f"job {name}", {k: v for k, v in job.items() if k != "steps"}, False)]
    for i, step in enumerate(steps, 1):
        cond = step.get("if") if isinstance(step, dict) else None
        label = step.get("name") if isinstance(step, dict) and isinstance(step.get("name"), str) else f"step {i}"
        guarded = isinstance(cond, str) and guards(cond)
        parts.append((f"job {name}, {label}", step, guarded))
    for where, node, guarded in parts:
        if guarded:
            continue
        for _, s in strings(node):
            for m in READ.finditer(s):
                n = m.group(1).upper()
                if n in ENV_ONLY and not GUARD_BEFORE.search(s[:m.start()]):
                    errors.append(f"{where} reads {n} on a dry run too: guard the step with if: env.DRY_RUN != 'true', or "
                                  f"read it as env.DRY_RUN != 'true' && secrets.{n} || ''")
    return list(dict.fromkeys(errors))


def check(path):
    errors = []
    try:
        with open(path, encoding="utf-8") as f:
            doc = yaml.safe_load(f)
    except (OSError, UnicodeDecodeError, yaml.YAMLError) as e:
        return [f"can't read it as YAML: {str(e).splitlines()[0] if str(e) else type(e).__name__}"]
    if not isinstance(doc, dict):
        return ["isn't a workflow (no mapping at the top)"]
    # PyYAML reads YAML 1.1, where the key `on` is True: every top-level key but jobs is outside any job, whatever it is
    for k, v in doc.items():
        if k == "jobs":
            continue
        reads, errs = problems_in({k: v} if isinstance(k, str) else v, "outside any job")
        errors += errs + [f"reads {n} outside any job" for n in reads]
    jobs = doc.get("jobs")
    if jobs is None:
        return errors
    if not isinstance(jobs, dict):
        return errors + ["jobs isn't a mapping"]
    for name, job in jobs.items():
        reads, errs = problems_in(job, f"job {name}")
        errors += errs
        if reads and not (isinstance(job, dict) and in_release(job)):
            errors.append(f"job {name} reads {' '.join(reads)} outside the release environment")
        elif reads:
            errors += unguarded_in_dry_run(name, job)
    return errors


def main(argv):
    if argv[1:] == ["--list"]:
        print("\n".join(ENV_ONLY))
        return 0
    if len(argv) > 2:
        print("usage: secrets-scope.py [--list | <workflows dir>]", file=sys.stderr)
        return 2
    d = argv[1] if len(argv) == 2 else os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "workflows")
    files = sorted(os.path.join(d, f) for f in os.listdir(d) if f.endswith((".yml", ".yaml"))) if os.path.isdir(d) else []
    if not files:
        print(f"::error::no workflows in {d}")
        return 2
    bad = False
    for path in files:
        for e in check(path):
            print(f"::error file={path}::{e}")
            bad = True
    if bad:
        return 1
    print(f"secrets-scope: {' '.join(ENV_ONLY)} read only in the release environment")
    return 0


try:
    import yaml
except ImportError:
    print("::error::secrets-scope.py needs PyYAML (python3-yaml)")
    sys.exit(2)

if __name__ == "__main__":
    sys.exit(main(sys.argv))
