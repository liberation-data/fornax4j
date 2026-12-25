#!/usr/bin/env python3
"""jdk-pins-check.py [<pins file> [<workflows dir>]]: the JDK pins (#1299). Defaults: the repository's
.github/jdk-pins.txt and .github/workflows; the local actions are the workflows dir's sibling `actions`.

This check makes .github/actions/setup-jdk the only declared way a job gets a JDK: every action a workflow or local
action uses is local or on INPUTS, and takes only the inputs INPUTS lists for it, each within its limit, so none fetches
files from outside this repository and the commit under check, or writes under .git, .github or the tool cache; no
workflow runs on a trigger that runs a fork's code with this repository's secrets; no env: sets a variable that changes
how a shell, Node or the JVM starts, or an action's input; no job or step runs in a container (a job's container:, or a
custom shell:), calls a reusable workflow from outside the repository, or has a service image; and every setup-jdk
step's major is pinned for each platform its job runs on. Outside it: a run: step can still fetch anything (the few
install and download shapes matched below are a tripwire, not a boundary, and review covers run: steps); the runner
image's own preinstalled JDKs; allowed actions run at whatever tag or ref they name (pinning actions to commit SHAs is
separate); a cache entry's contents aren't constrained by path: (actions/cache extracts with absolute paths), so caches
are trusted as far as the branches that write them; and the env list is a tripwire too (a run: step can write
$GITHUB_ENV).

Each workflow and each local action is parsed as YAML (yaml.safe_load), so flow style, quoting, anchors and comments
are read as GitHub reads them, and nothing here reads a name, a description or a comment. The rules:
- A step's uses: is ./.github/actions/setup-jdk; another local action under .github/actions, which must be composite
  and whose steps are checked by these same rules; or owner/repo[/path]@ref with owner/repo[/path] in INPUTS. Every
  docker:// fails. actions/setup-java may appear only in setup-jdk's own action.yml, and there as distribution: jdkfile.
- The with: of setup-jdk or an action in INPUTS is a mapping. Its keys, read as GitHub reads them (any case, a space as
  _), are each in INPUTS for that action, once. Each value is within its limit: any; one of the exact texts or
  expressions given (checkout's repository: this one, its ref: the commit under check); a number; true or false; or a
  PATH. Each line of a PATH (but a ! exclude in actions/cache's, a GLOB_PATH) is ASCII, and either a workspace path
  that isn't the workspace itself, has no .. or ~ (a Windows short name: GITHUB~1) and doesn't start with .git (in any
  case: .git's hooks, .github, .gitmodules), or one under ${{ runner.temp }}/ or HOME_ROOTS; ${{ matrix.<key> }} in it
  is resolved through the job's matrix and each value's lines checked; another expression or a glob fails. A
  READ_PATH, files only hashed for a cache key, may be under .github.
- No workflow's on: has pull_request_target or workflow_run.
- No env: (a workflow's, a job's, or a step's, in a workflow or a local action) sets a name ENV_DENY matches, in any
  case, to a non-empty value.
- A shell: (a step's, or defaults.run's of a job or a workflow; ${{ matrix.<key> }} resolved as runs-on's is) is one
  of SHELLS: GitHub's built-in ones, or msys2 {0}.
- A job-level uses: (a reusable workflow) is ./.github/workflows/<file>.yml. A job has no container: and no services:.
- Every setup-jdk step has with.version, a major (22, 25). Its job's platforms come from runs-on: a runner label, or
  ${{ matrix.<key> }} resolved through the job's matrix (its values, exclude and include, as GitHub expands them). A
  label maps to a platform by RUNNERS; anything else (a list, a group, another expression, a label RUNNERS refuses)
  fails as one it can't place. A setup-jdk step in a local action counts for every job that uses that action.
- The pins file: one "<major> <platform> <build> <sha256> <url>" a line, the build in the URL's file name, one line per
  major and platform; each pin is needed by some setup-jdk step, and each step's major is pinned for its platforms.
- The tripwire: run: values, and with: values of allowed actions (msys2's install: and pacboy: read as pacman -S), are
  matched against TRIPWIRE's command shapes, after dropping shell comments.

Exit 0 all pinned, 1 a problem (each named), 2 no pins file, no workflows, no PyYAML or a usage error.
"""
import collections
import fnmatch
import itertools
import os
import posixpath
import re
import sys

SETUP_JDK = "./.github/actions/setup-jdk"
SETUP_JAVA = "actions/setup-java"
LOCAL_ACTIONS = "./.github/actions/"
# a reusable workflow in this repository: a file directly in .github/workflows, as GitHub requires
LOCAL_WORKFLOW = re.compile(r"\./\.github/workflows/[^/]+\.ya?ml")
PLATFORMS = ("linux-x64", "linux-aarch64", "mac-aarch64", "windows-x64", "windows-aarch64")
# A runner label's platform, the first pattern that matches (lower case); None: no pins for it
RUNNERS = [
    ("ubuntu-*-arm", "linux-aarch64"), ("ubuntu-*-arm64", "linux-aarch64"), ("ubuntu-*", "linux-x64"),
    ("macos-13", None), ("macos-*-intel", None), ("macos-*-large", None), ("macos-*", "mac-aarch64"),
    ("windows-*-arm", "windows-aarch64"), ("windows-*-arm64", "windows-aarch64"), ("windows-*", "windows-x64"),
]
MATRIX_REF = re.compile(r"\$\{\{\s*matrix\.([A-Za-z_][A-Za-z0-9_-]*)\s*\}\}")
MAJOR = re.compile(r"[1-9][0-9]*")

# A with: value's limit: ANY; a Value, which the value (true/false and numbers as text) matches whole once trimmed;
# PINNED, setup-jdk's version, a major checked against the pins; PATH, paths a step may write to; GLOB_PATH, those as
# actions/cache reads them, where a ! line excludes; or READ_PATH, files a step only hashes for a cache key, which may be
# under .github
ANY = None
Value = collections.namedtuple("Value", "pattern what")
PINNED, PATH, GLOB_PATH, READ_PATH = "pinned", "path", "glob path", "read path"
BOOL = Value(re.compile(r"true|false", re.I), "true or false")
DIGITS = Value(re.compile(r"[0-9]+"), "a number")


def exactly(*texts):
    """A Value that is one of texts, each ${{ ... }} in them with any spacing inside the braces."""
    def pattern(text):
        parts = re.split(r"\$\{\{ (.*?) \}\}", text)   # literal, expression, literal, ...
        return "".join(re.escape(p) if i % 2 == 0 else r"\$\{\{\s*" + re.escape(p) + r"\s*\}\}"
                       for i, p in enumerate(parts))
    return Value(re.compile("|".join(map(pattern, texts))), " or ".join(repr(t) if t else "empty" for t in texts))


# The actions the workflows use, each getting no JDK: owner/repo[/path] (lower case, any ref) or setup-jdk, each with
# the inputs it may take and their limits. Every other input fails: one is added only if it fetches nothing from
# outside this repository and the commit under check, and writes nothing under .git, .github or the tool cache.
INPUTS = {
    # this repository at the commit under check: the push's, or the pull request's head
    "actions/checkout": {
        "repository": exactly("${{ github.repository }}"),
        "ref": exactly("${{ github.sha }}", "${{ github.event.pull_request.head.sha }}"),
        "path": PATH, "fetch-depth": DIGITS, "persist-credentials": BOOL},
    # an artifact this run uploaded (no repository: or run-id:)
    "actions/download-artifact": {"name": ANY, "pattern": ANY, "path": PATH, "merge-multiple": BOOL},
    # the files a job names (Gradle's, the models', the natives'); installs nothing
    "actions/cache": {"path": GLOB_PATH, "key": ANY, "restore-keys": ANY},
    "actions/cache/restore": {"path": GLOB_PATH, "key": ANY, "restore-keys": ANY, "lookup-only": BOOL,
                              "fail-on-cache-miss": BOOL},
    "actions/cache/save": {"path": GLOB_PATH, "key": ANY},
    # outbound only: what they read leaves the job
    "actions/upload-artifact": {"name": ANY, "path": ANY, "if-no-files-found": ANY, "retention-days": ANY},
    "actions/upload-pages-artifact": {"path": ANY},
    "actions/deploy-pages": {},
    # Node.js for the website and its tests, from its default source
    "actions/setup-node": {"node-version": DIGITS, "cache": exactly("npm"), "cache-dependency-path": READ_PATH},
    # Gradle's caching; runs on the JDK already on PATH, provisions none
    "gradle/actions/setup-gradle": {"cache-read-only": BOOL},
    # MSYS2 and the packages install: and pacboy: name, which the tripwire reads
    "msys2/setup-msys2": {"msystem": ANY, "update": BOOL, "install": ANY, "pacboy": ANY},
    # only in setup-jdk's own action.yml, installing the file its first step checked
    "actions/setup-java": {
        "distribution": exactly("jdkfile"),
        "jdk-file": exactly("${{ steps.pin.outputs.file }}"),
        "java-version": exactly("${{ steps.pin.outputs.build }}"),
        "cache": exactly("${{ inputs.cache }}"),
        "cache-dependency-path": exactly("${{ inputs.cache-dependency-path }}")},
    "./.github/actions/setup-jdk": {"version": PINNED, "cache": exactly("maven", "gradle", ""),
                                    "cache-dependency-path": READ_PATH},
}
# The places outside the workspace a PATH may name: the job's temp directory, and the models' and Gradle's caches
TEMP = re.compile(r"\$\{\{\s*runner\.temp\s*\}\}/")
HOME_ROOTS = ("~/.cache/huggingface/", "~/.gradle/caches/", "~/.gradle/wrapper/dists/")
# Triggers that run a workflow with this repository's secrets on code or artifacts from a fork
TRIGGERS = ("pull_request_target", "workflow_run")
# The env: names that change how a shell, Node or the JVM starts, where tools come from, or an action's inputs as it
# reads them (INPUT_<NAME>) (any case): a tripwire
ENV_DENY = re.compile(r"INPUT_.*|BASH_ENV|ENV|NODE_OPTIONS|RUNNER_TOOL_CACHE|AGENT_TOOLSDIRECTORY|JAVA_HOME.*|JDK_HOME|"
                      r"JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS|JAVA_OPTS|GRADLE_OPTS|MAVEN_OPTS|PATH|LD_PRELOAD|"
                      r"DYLD_.*", re.I)

# The tripwire: command shapes that install or download a JDK, in lower case, within one command (no ; | or && before
# the match). Not a boundary: a run: step can fetch a JDK in ways no pattern sees.
CMD = r"(?:[^\n;|&]|&(?!&))*?"
TRIPWIRE = [
    ("apt install of a JDK", re.compile(
        r"\bapt(?:-get)?\b" + CMD + r"\binstall\b" + CMD + r"(?:openjdk|default-j(?:dk|re))")),
    ("package manager install of a JDK", re.compile(
        r"\b(?:dnf|yum|brew|choco|winget|pacman)\b" + CMD + r"(?:\binstall\b|(?<![\w-])-s\w*)" + CMD
        + r"(?:openjdk|temurin|jdk)")),
    ("sdkman install of java", re.compile(r"\bsdk\s+install\s+java\b")),
    ("download from a JDK vendor", re.compile(
        r"\b(?:curl|wget)\b" + CMD + r"(?:adoptium|azul|corretto|bell-sw|graalvm|oracle\.com/java)")),
]
# msys2/setup-msys2's inputs that are pacman package lists
PACMAN_INPUTS = {("msys2/setup-msys2", "install"), ("msys2/setup-msys2", "pacboy")}
# The shells a run: step may use: GitHub's built-in ones, and msys2/setup-msys2's. A custom shell is any command, one
# that runs each step in a container among them.
SHELLS = {"bash", "sh", "pwsh", "powershell", "cmd", "python", "msys2 {0}"}


def platform_of(label):
    """The platform a runner label runs on, or None for a label with no pins or one this can't place."""
    if not isinstance(label, str) or "${{" in label:
        return None
    for pattern, platform in RUNNERS:
        if fnmatch.fnmatchcase(label.strip().lower(), pattern):
            return platform
    return None


def tripwire(text):
    """The first TRIPWIRE shape in text (a shell script or an input), its comments dropped, or None."""
    lines = []
    for line in text.replace("\\\n", " ").splitlines():
        if line.lstrip().startswith("#"):
            continue
        # a comment after code, when no quote follows it (a # in a quoted string is kept)
        lines.append(re.sub(r"\s#[^'\"]*$", "", line))
    low = "\n".join(lines).lower()
    return next((shape for shape, pattern in TRIPWIRE if pattern.search(low)), None)


def strings(node):
    if isinstance(node, str):
        yield node
    elif isinstance(node, dict):
        for v in node.values():
            yield from strings(v)
    elif isinstance(node, list):
        for v in node:
            yield from strings(v)


def matrix_combos(matrix):
    """The job's matrix combinations as GitHub expands them (the product of its lists, less exclude's, then include's
    added or merged), or None when an expression or another shape makes them unknowable."""
    if not isinstance(matrix, dict):
        return None
    base = {k: v for k, v in matrix.items() if k not in ("include", "exclude")}
    if not all(isinstance(k, str) and isinstance(v, list) for k, v in base.items()):
        return None
    include, exclude = matrix.get("include", []), matrix.get("exclude", [])
    if not (isinstance(include, list) and isinstance(exclude, list)
            and all(isinstance(e, dict) for e in include + exclude)):
        return None
    combos = [dict(zip(base, vs)) for vs in itertools.product(*base.values())] if base else []
    combos = [c for c in combos if not any(all(k in c and c[k] == v for k, v in e.items()) for e in exclude)]
    # each include merges into every combination from the lists whose original values it doesn't overwrite (values an
    # earlier include added may be); one that merges into none is a combination of its own, which later ones don't join
    originals = [dict(c) for c in combos]
    added = []
    for e in include:
        matched = False
        for c, o in zip(combos, originals):
            if all(o[k] == v for k, v in e.items() if k in o):
                c.update(e)
                matched = True
        if not matched:
            added.append(dict(e))
    return combos + added


def matrix_values(job, text, noun, inside=False):
    """(values, None) for the values a string takes in a job (job None: outside any): itself, or ${{ matrix.<key> }}
    resolved through the job's matrix (the whole string, or with inside each one in it); or (None, why) when it can't
    be read."""
    m = MATRIX_REF.fullmatch(text.strip())
    keys = MATRIX_REF.findall(text) if inside else [m.group(1)] if m else []
    if not keys:
        return [text], None
    strategy = job.get("strategy") if isinstance(job, dict) else None
    combos = matrix_combos(strategy.get("matrix")) if isinstance(strategy, dict) else None
    if not combos:
        return None, f"{text.strip()}, with no matrix this can read"
    values = []
    for c in combos:
        bad = [c.get(k) for k in keys if not isinstance(c.get(k), str)]
        if bad:
            return None, f"{text.strip()}, whose value isn't one {noun} in every combination ({bad[0]!r})"
        values.append(MATRIX_REF.sub(lambda r: c[r.group(1)], text) if inside else c[keys[0]])
    return list(dict.fromkeys(values)), None


def path_problem(line, read_only=False):
    """Why one line of a PATH (or READ_PATH, read_only) value isn't one this check allows, or None: an ASCII workspace
    path that isn't the workspace itself, has no .. or ~ and (unless read_only) doesn't start with .git; or one under
    ${{ runner.temp }}/ or HOME_ROOTS. No other expression, no glob."""
    if not line.isascii():
        return "not ASCII (a file system may read a letter as another: .g\u0131thub as .github)"
    if TEMP.match(line):
        rest = line[TEMP.match(line).end():]
    elif any(line == r.rstrip("/") or line.startswith(r) for r in HOME_ROOTS):
        rest = line[1:]
    else:
        rest = None
    segments = (rest if rest is not None else line).replace("\\", "/").split("/")
    if "${{" in (rest if rest is not None else line):
        return "an expression this check doesn't resolve"
    if any(c in line for c in "*?["):
        return "a glob"
    if ".." in segments:
        return "a .. segment"
    if rest is not None:
        return None if rest.strip("/") else "a root itself"
    if line.startswith(("/", "\\", "~", "$", "%")) or re.match(r"[A-Za-z]:", line):
        return "outside the workspace"
    if "~" in line:
        return "a ~, as in a Windows short name (GITHUB~1 for .github)"
    norm = posixpath.normpath(line.replace("\\", "/"))
    if norm == ".":
        return "the workspace itself"
    if not read_only and norm.lower().startswith(".git"):
        return ("under .git or .github (or .gitmodules and the like), where git's hooks and config, the local actions "
                "and workflows are")
    return None


def runners(job):
    """(labels, None) for the runner labels a job runs on, or (None, why) when runs-on can't be placed."""
    runs_on = job.get("runs-on")
    if isinstance(runs_on, str):
        return matrix_values(job, runs_on, "label")
    return None, repr(runs_on) if runs_on is not None else "(none)"


class Check:
    def __init__(self, pins, workflows):
        self.pins, self.workflows = pins, workflows
        self.actions = os.path.join(os.path.dirname(os.path.abspath(workflows)), "actions")
        self.errors = []
        self.checked = {}   # local action path -> its setup-jdk steps' versions (None while being checked)

    def err(self, path, msg, line=None):
        self.errors.append(f"::error file={path}{f',line={line}' if line else ''}::{msg}")

    def shell(self, node, job, path, where):
        """Checks a shell: (a step's, or defaults.run's of a job or a workflow) is one of SHELLS in each combination."""
        shell = node.get("shell") if isinstance(node, dict) else None
        if shell is None:
            return
        values, why = matrix_values(job, shell, "shell") if isinstance(shell, str) else (None, repr(shell))
        if values is None:
            self.err(path, f"{where}: can't read shell: ({why})")
        for v in values or []:
            if " ".join(v.split()) not in SHELLS:
                self.err(path, f"{where}: shell {v!r} isn't one this check knows ({', '.join(sorted(SHELLS))}): a "
                               "custom shell can run each step in a container; add it to SHELLS in a reviewed change")

    def inputs(self, action, with_, job, path, label):
        """Checks a step's with: against INPUTS[action]: a mapping whose keys, read as GitHub reads them (lower case,
        a space as _), are each listed once, each value within its limit. Returns {key as read: value}."""
        if with_ is None:
            return {}
        if not isinstance(with_, dict):
            self.err(path, f"{label}: {action}: with: isn't a mapping")
            return {}
        allowed, read = INPUTS[action], {}
        for key, value in with_.items():
            k = str(key).strip().lower().replace(" ", "_")
            if k in read:
                self.err(path, f"{label}: {action}: with: {key} is given twice (keys match in any case)")
                continue
            read[k] = value
            if k not in allowed:
                self.err(path, f"{label}: {action}: with: {key} isn't in INPUTS. Add it in a reviewed change "
                               "(.github/scripts/jdk-pins-check.py) only if it fetches nothing from outside this "
                               "repository and the commit under check, and writes nothing under .git, .github or the "
                               "tool cache.")
                continue
            limit = allowed[k]
            if limit in (ANY, PINNED):
                continue
            text = (str(value).lower() if isinstance(value, bool) else "" if value is None
                    else str(value) if isinstance(value, (str, int, float)) else None)
            if text is None:
                self.err(path, f"{label}: {action}: with: {key} isn't text")
            elif isinstance(limit, Value):
                if not limit.pattern.fullmatch(text.strip()):
                    self.err(path, f"{label}: {action}: with: {key} {text!r} isn't {limit.what}")
            else:
                self.paths(text, limit, job, path, f"{label}: {action}: with: {key}")
        return read

    def paths(self, text, limit, job, path, where):
        """Checks each line of a PATH, GLOB_PATH or READ_PATH value, ${{ matrix.<key> }} resolved in each, but a
        GLOB_PATH's or READ_PATH's ! excludes (a PATH's ! is part of the path: checkout and download-artifact read the
        whole value as one path, so a ! line's .. counts)."""
        lines = [line.strip() for line in text.splitlines()
                 if line.strip() and (limit == PATH or not line.strip().startswith("!"))]
        if not lines:
            self.err(path, f"{where} names no path")
        for line in lines:
            values, why = matrix_values(job, line, "path", inside=True)
            if values is None:
                self.err(path, f"{where}: can't read {why}")
            # a matrix value can hold a line break, so each value's own lines, as the action splits them
            for v in (w.strip() for x in values or [] for w in x.splitlines() if w.strip()):
                if why := path_problem(v, limit == READ_PATH):
                    self.err(path, f"{where}: {v!r} is {why}: a path is one in the workspace (outside .git and "
                                   ".github if a step writes there) or under ${{ runner.temp }}/, "
                                   + ", ".join(HOME_ROOTS))

    def env(self, node, path, where):
        """Checks an env: (a workflow's, a job's or a step's) sets none of ENV_DENY's names to a non-empty value."""
        env = node.get("env") if isinstance(node, dict) else None
        if env is None:
            return
        if not isinstance(env, dict):
            self.err(path, f"{where}: env: isn't a mapping this check can read")
            return
        for key, value in env.items():
            if ENV_DENY.fullmatch(str(key).strip()) and value not in ("", None):
                self.err(path, f"{where}: env: {key} changes how a shell, Node or the JVM starts, where tools "
                               "come from, or an action's input: set an input in with:, or use another name")

    # --- the pins file ---
    def read_pins(self):
        have, name = [], os.path.basename(self.pins)
        try:
            with open(self.pins, encoding="utf-8", newline="") as f:
                text = f.read()
        except (OSError, UnicodeDecodeError) as e:
            self.err(self.pins, f"{name}: can't read it: {e}")
            return have
        for n, line in enumerate(text.split("\n"), 1):
            line = line.removesuffix("\r")
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            where = f"{name}:{n}:"
            fields = line.split()
            if len(fields) != 5:
                self.err(self.pins, f"{where} not <major> <platform> <build> <sha256> <url>: {line}", n)
                continue
            major, platform, build, sha, url = fields
            if not MAJOR.fullmatch(major):
                self.err(self.pins, f"{where} major '{major}' is not a number", n)
            if platform not in PLATFORMS:
                self.err(self.pins, f"{where} unknown platform '{platform}' ({', '.join(PLATFORMS)})", n)
            if not re.fullmatch(re.escape(major) + r"(\.[0-9]+)*\+[0-9]+", build):
                self.err(self.pins, f"{where} build '{build}' is not a JDK {major} build like {major}.0.1+8", n)
            if not re.fullmatch(r"[0-9a-f]{64}", sha):
                self.err(self.pins, f"{where} '{sha}' is not a SHA-256 (64 lowercase hex digits)", n)
            ext = "zip" if platform.startswith("windows-") else "tar.gz"
            if not re.fullmatch(r"https://\S+/[^/\s]+\." + re.escape(ext), url):
                self.err(self.pins, f"{where} the URL is not an https .{ext}: {url}", n)
            # the archive's name carries the build, + as _ (OpenJDK25U-jdk_x64_linux_hotspot_25.0.1_8.tar.gz)
            if not url.rsplit("/", 1)[-1].endswith(f"_{build.replace('+', '_', 1)}.{ext}"):
                self.err(self.pins, f"{where} the URL's file isn't build {build}'s: {url.rsplit('/', 1)[-1]}", n)
            if (major, platform) in have:
                self.err(self.pins, f"{where} JDK {major} for {platform} is pinned twice", n)
            have.append((major, platform))
        return have

    # --- steps, in a workflow's job or a local action ---
    def steps(self, steps, path, where, in_setup_jdk=False, job=None):
        """Checks each step; returns the setup-jdk majors they reach (local actions' included), each as (major, where
        it was asked). A setup-jdk step whose version isn't a major fails here, once, and isn't returned."""
        if steps is None:
            return []
        if not isinstance(steps, list):
            self.err(path, f"{where}: steps isn't a list")
            return []
        versions = []
        for i, step in enumerate(steps, 1):
            named = isinstance(step, dict) and isinstance(step.get("name"), str)
            label = f"{where}, step {step['name'] if named else i}"
            if not isinstance(step, dict):
                self.err(path, f"{label} isn't a mapping")
                continue
            self.shell(step, job, path, label)
            self.env(step, path, label)
            run = step.get("run")
            if isinstance(run, str) and (shape := tripwire(run)):
                self.err(path, f"{label} gets a JDK outside {SETUP_JDK} ({shape}): use it")
            uses = step.get("uses")
            if uses is None:
                continue
            if not isinstance(uses, str):
                self.err(path, f"{label}: uses: isn't a string")
                continue
            uses = uses.strip()
            if uses.startswith("./"):
                # the path as it resolves: ./.github/actions/./setup-jdk is setup-jdk
                uses = "./" + posixpath.normpath(uses)
            if uses.rstrip("/") == SETUP_JDK:
                with_ = self.inputs(SETUP_JDK, step.get("with"), job, path, label)
                version = with_.get("version")
                if version is None or version == "":
                    self.err(path, f"{label} has a setup-jdk step with no version")
                elif isinstance(version, bool) or not MAJOR.fullmatch(str(version).strip()):
                    self.err(path, f"{label} asks setup-jdk for version {version!r}, not a major")
                else:
                    versions.append((str(version).strip(), label))
            elif uses.startswith("./"):
                versions += self.local_action(uses, path, label)
            elif uses.lower().startswith("docker://"):
                self.err(path, f"{label}: {uses}: a Docker image can hold any JDK; use {SETUP_JDK}")
            else:
                name = uses.split("@", 1)[0].lower()
                if "@" not in uses:
                    self.err(path, f"{label}: {uses}: not owner/repo[/path]@ref")
                elif name == SETUP_JAVA and not in_setup_jdk:
                    self.err(path, f"{label} uses {SETUP_JAVA} directly: use {SETUP_JDK}")
                elif name not in INPUTS:
                    self.err(path, f"{label}: {uses}: not on the list of actions that get no JDK; if it gets none, "
                                   "add it to INPUTS in a reviewed change (.github/scripts/jdk-pins-check.py)")
                else:
                    with_ = self.inputs(name, step.get("with"), job, path, label)
                    if name == SETUP_JAVA and with_.get("distribution") != "jdkfile":
                        self.err(path, f"{label}: {SETUP_JAVA} in setup-jdk must use distribution: jdkfile")
                    for key, value in with_.items():
                        texts = ["pacman -S " + " ".join(s.split()) if (name, key) in PACMAN_INPUTS else s
                                 for s in strings(value)]
                        if shape := next(filter(None, map(tripwire, texts)), None):
                            self.err(path, f"{label}: with: {key} gets a JDK outside {SETUP_JDK} ({shape}): use it")
        return versions

    def local_action(self, uses, path, label):
        """Checks the local action uses names (once), returning the setup-jdk versions its steps reach."""
        rel = uses.rstrip("/")[len(LOCAL_ACTIONS):] if uses.startswith(LOCAL_ACTIONS) else None
        if not rel or ".." in rel.split("/"):
            self.err(path, f"{label}: {uses}: a local action outside {LOCAL_ACTIONS.rstrip('/')}, which this check "
                           "doesn't read")
            return []
        d = os.path.join(self.actions, *rel.split("/"))
        file = next((f for f in (os.path.join(d, "action.yml"), os.path.join(d, "action.yaml")) if os.path.isfile(f)),
                    None)
        if file is None:
            self.err(path, f"{label}: {uses}: no action.yml there")
            return []
        return self.action_file(file)

    def action_file(self, file):
        key = os.path.realpath(file)
        if key in self.checked:
            return self.checked[key] or []
        self.checked[key] = None
        rel = os.path.relpath(file, self.actions)
        doc = self.load(file)
        versions = []
        if doc is not None:
            runs = doc.get("runs")
            using = runs.get("using") if isinstance(runs, dict) else None
            if using != "composite":
                self.err(file, f"{rel}: runs.using is {using!r}: a local action must be composite, so this check can "
                               "read its steps")
            else:
                setup_jdk = os.path.dirname(rel).replace(os.sep, "/") == "setup-jdk"
                versions = self.steps(runs.get("steps"), file, rel, in_setup_jdk=setup_jdk)
        self.checked[key] = versions
        return versions

    def load(self, path):
        try:
            with open(path, encoding="utf-8") as f:
                doc = yaml.safe_load(f)
        except (OSError, UnicodeDecodeError, yaml.YAMLError) as e:
            self.err(path, f"can't read it as YAML: {str(e).splitlines()[0] if str(e) else type(e).__name__}")
            return None
        if not isinstance(doc, dict):
            self.err(path, "isn't a mapping at the top")
            return None
        return doc

    # --- workflows ---
    def workflow(self, path, need):
        """Checks a workflow's jobs, adding to need each (major, platform) a setup-jdk step runs on."""
        f = os.path.basename(path)
        doc = self.load(path)
        if doc is None:
            return
        jobs = doc.get("jobs")
        if not isinstance(jobs, dict):
            self.err(path, f"{f}: jobs isn't a mapping")
            return
        on = doc.get("on", doc.get(True))   # YAML 1.1 reads a bare on as true
        events = on if isinstance(on, (list, dict)) else [on]
        for event in TRIGGERS:
            if event in [str(e).strip().lower() for e in events]:
                self.err(path, f"{f}: on: {event} runs with this repository's secrets on what a fork sends")
        self.env(doc, path, f)
        defaults = doc.get("defaults")
        self.shell(defaults.get("run") if isinstance(defaults, dict) else None, None, path, f)
        for name, job in jobs.items():
            where = f"{f}: job {name}"
            if not isinstance(job, dict):
                self.err(path, f"{where} isn't a mapping")
                continue
            if "uses" in job:
                if not (isinstance(job["uses"], str) and LOCAL_WORKFLOW.fullmatch(job["uses"].strip())):
                    self.err(path, f"{where} calls {job['uses']!r}, a reusable workflow this check doesn't read: only "
                                   "./.github/workflows/<file>.yml ones, which it reads")
                continue
            if "container" in job:
                self.err(path, f"{where} runs in a container, whose image can hold any JDK: run on the runner, with "
                               f"{SETUP_JDK}")
            if "services" in job:
                self.err(path, f"{where} has services:, whose images can hold any JDK")
            defaults = job.get("defaults")
            self.shell(defaults.get("run") if isinstance(defaults, dict) else None, job, path, where)
            self.env(job, path, where)
            versions = self.steps(job.get("steps"), path, where, job=job)
            if not versions:
                continue
            labels, why = runners(job)
            if labels is None:
                self.err(path, f"{where}: can't place runs-on on a platform ({why}): give a runner label, or "
                               "${{ matrix.<key> }} with a label in each of the matrix's combinations")
            for label in labels or []:
                platform = platform_of(label)
                if platform is None:
                    self.err(path, f"{where}: can't place runner '{label}' on a platform, or it has no pins")
                    continue
                for major, _ in versions:
                    need.setdefault((major, platform), []).append((path, where, label))

    def run(self):
        have = self.read_pins()
        need = {}
        files = sorted(os.listdir(self.workflows))
        for f in files:
            if f.lower().endswith((".yml", ".yaml")):   # in any case: GitHub may read .YML
                self.workflow(os.path.join(self.workflows, f), need)
        # every local action, used or not
        if os.path.isdir(self.actions):
            for a in sorted(os.listdir(self.actions)):
                for n in ("action.yml", "action.yaml"):
                    if os.path.isfile(os.path.join(self.actions, a, n)):
                        self.action_file(os.path.join(self.actions, a, n))
        for (major, platform), uses in need.items():
            if (major, platform) not in have:
                for path, where, label in dict.fromkeys(uses):
                    self.err(path, f"{where} needs JDK {major} for {platform} ({label}), not pinned in "
                                   f"{os.path.basename(self.pins)}")
        for major, platform in have:
            if (major, platform) not in need:
                self.err(self.pins, f"{os.path.basename(self.pins)}: JDK {major} for {platform} is pinned, but no "
                                    "workflow's setup-jdk step runs on it")
        return have


def main(argv):
    if len(argv) > 3:
        print("usage: jdk-pins-check.py [<pins file> [<workflows dir>]]", file=sys.stderr)
        return 2
    github = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
    pins = argv[1] if len(argv) > 1 else os.path.join(github, "jdk-pins.txt")
    workflows = argv[2] if len(argv) > 2 else os.path.join(github, "workflows")
    if not os.path.isfile(pins):
        print(f"::error::no pins file at {pins}")
        return 2
    if not os.path.isdir(workflows):
        print(f"::error::no workflows at {workflows}")
        return 2
    check = Check(pins, workflows)
    have = check.run()
    if check.errors:
        print("\n".join(dict.fromkeys(check.errors)))
        print(f"jdk-pins: {len(dict.fromkeys(check.errors))} problem(s)")
        return 1
    print(f"jdk-pins: {len(have)} pins, each used; every setup-jdk step's platforms pinned, every action and input "
          "allowed")
    return 0


try:
    import yaml
except ImportError:
    print("::error::jdk-pins-check.py needs PyYAML (python3-yaml)")
    sys.exit(2)

if __name__ == "__main__":
    sys.exit(main(sys.argv))
