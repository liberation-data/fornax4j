#!/usr/bin/env python3
"""jdk-pins-check.py [<pins file> [<workflows dir>]]: the JDK pins (#1299). Defaults: the repository's
.github/jdk-pins.txt and .github/workflows; the local actions are the workflows dir's sibling `actions`.

This check makes .github/actions/setup-jdk the only declared way a job gets a JDK: every action a workflow or local
action uses is on ALLOWED or is local, and none checks out or downloads another repository's files; no job or step runs
in a container (a job's container:, or a custom shell:), calls a reusable workflow from outside the repository, or has
a service image; and every setup-jdk step's major is pinned for each platform its job runs on. A run: step can still
fetch anything; the few install and download shapes matched below are a tripwire, not a boundary, and review covers
run: steps. The runner image's own preinstalled JDKs are outside it.

Each workflow and each local action is parsed as YAML (yaml.safe_load), so flow style, quoting, anchors and comments
are read as GitHub reads them, and nothing here reads a name, a description or a comment. The rules:
- A step's uses: is ./.github/actions/setup-jdk; another local action under .github/actions, which must be composite
  and whose steps are checked by these same rules; or owner/repo[/path]@ref with owner/repo[/path] on ALLOWED. Every
  docker:// fails. actions/setup-java may appear only in setup-jdk's own action.yml, and there as distribution: jdkfile.
  actions/checkout and actions/download-artifact take no repository: but ${{ github.repository }}.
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
import fnmatch
import itertools
import os
import posixpath
import re
import sys

# The third-party actions the workflows use, each getting no JDK: owner/repo[/path], lower case, any ref
ALLOWED = {
    "actions/cache": "caches files a job names (Gradle's caches here); installs nothing",
    "actions/cache/restore": "actions/cache's restore half",
    "actions/cache/save": "actions/cache's save half",
    "actions/checkout": "checks out the repository",
    "actions/deploy-pages": "publishes the website's Pages artifact",
    "actions/download-artifact": "downloads an artifact an earlier job uploaded",
    "actions/setup-node": "installs Node.js for the website and its tests",
    "actions/upload-artifact": "uploads files as an artifact",
    "actions/upload-pages-artifact": "packs the website for actions/deploy-pages",
    "gradle/actions/setup-gradle": "sets up Gradle's caching; runs on the JDK already on PATH, provisions none",
    "msys2/setup-msys2": "installs MSYS2 and the packages its install: names, which the tripwire reads",
}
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
# Allowed actions whose repository: input brings another repository's files, which can hold a JDK or replace a local
# action; this repository's own, ${{ github.repository }}, is the only one they may name
OWN_REPOSITORY = {"actions/checkout", "actions/download-artifact"}
THIS_REPOSITORY = re.compile(r"\$\{\{\s*github\.repository\s*\}\}")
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


def matrix_values(job, text, noun):
    """(values, None) for the values a string takes in a job (job None: outside any): itself, or ${{ matrix.<key> }}
    resolved through the job's matrix; or (None, why) when it can't be read."""
    m = MATRIX_REF.fullmatch(text.strip())
    if not m:
        return [text], None
    strategy = job.get("strategy") if isinstance(job, dict) else None
    combos = matrix_combos(strategy.get("matrix")) if isinstance(strategy, dict) else None
    if not combos:
        return None, f"{text.strip()}, with no matrix this can read"
    values = [c.get(m.group(1)) for c in combos]
    bad = [v for v in values if not isinstance(v, str)]
    if bad:
        return None, f"{text.strip()}, whose value isn't one {noun} in every combination ({bad[0]!r})"
    return list(dict.fromkeys(values)), None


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

    # --- the pins file ---
    def read_pins(self):
        have, name = [], os.path.basename(self.pins)
        with open(self.pins, encoding="utf-8", newline="") as f:
            text = f.read()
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
            with_ = step.get("with")
            if uses.rstrip("/") == SETUP_JDK:
                version = with_.get("version") if isinstance(with_, dict) else None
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
                elif name == SETUP_JAVA:
                    if not in_setup_jdk:
                        self.err(path, f"{label} uses {SETUP_JAVA} directly: use {SETUP_JDK}")
                    elif not (isinstance(with_, dict) and with_.get("distribution") == "jdkfile"):
                        self.err(path, f"{label}: {SETUP_JAVA} in setup-jdk must use distribution: jdkfile")
                elif name not in ALLOWED:
                    self.err(path, f"{label}: {uses}: not on the list of actions that get no JDK; if it gets none, "
                                   "add it to ALLOWED in a reviewed change (.github/scripts/jdk-pins-check.py)")
                elif isinstance(with_, dict):
                    repo = with_.get("repository")
                    if name in OWN_REPOSITORY and repo is not None and not (
                            isinstance(repo, str) and THIS_REPOSITORY.fullmatch(repo.strip())):
                        self.err(path, f"{label}: {uses}: with: repository {repo!r} brings another repository's files, "
                                       "which can hold a JDK or replace a local action")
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
            if f.endswith((".yml", ".yaml")):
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
    print(f"jdk-pins: {len(have)} pins, each used; every setup-jdk step's platforms pinned, every action allowed")
    return 0


try:
    import yaml
except ImportError:
    print("::error::jdk-pins-check.py needs PyYAML (python3-yaml)")
    sys.exit(2)

if __name__ == "__main__":
    sys.exit(main(sys.argv))
