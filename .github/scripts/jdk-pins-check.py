#!/usr/bin/env python3
"""jdk-pins-check.py [<pins file> [<workflows dir>]]: the JDK pins (#1299). Defaults: the repository's
.github/jdk-pins.txt and .github/workflows; the local actions are the workflows dir's sibling `actions`.

A job's JDK comes through .github/actions/setup-jdk, which installs the exact build and SHA-256 that jdk-pins.txt
names. This check keeps it that way as the workflows change. It parses each workflow and local action as YAML
(yaml.safe_load) and checks:
- every setup-jdk step's version is a major, pinned for each platform its job runs on (runs-on: a runner label, or
  ${{ matrix.<key> }} expanded through the job's matrix as GitHub expands it; RUNNERS maps a label to a platform, and
  one it can't place fails);
- the pins file: one "<major> <platform> <build> <sha256> <url>" a line, the build in the URL's file name, one line per
  major and platform, and every pin used by some setup-jdk step;
- actions/setup-java appears only in setup-jdk's own action.yml, and there with distribution: jdkfile;
- every other action a step uses is local or named in ACTIONS (a new one is a reviewed edit to the list);
- no docker:// step, no job container: or services:, and no reusable workflow but ./.github/workflows/<file>.yml;
- a local action is under .github/actions and composite, and its steps are checked by these same rules;
- tripwires: no env: (a workflow's, a job's or a step's) sets JAVA_HOME* or JDK_HOME, and no run: step, nor
  msys2/setup-msys2's install: or pacboy: (read as pacman -S), matches one of TRIPWIRE's JDK install or download shapes.

It catches drift, not a hostile change: what other actions and steps do (their inputs, run: steps, $GITHUB_ENV,
caches) is code review's job. Checking the JDK setup-jdk installs is #1303; auditing the workflows in general is #1304.

Exit 0 all pinned, 1 a problem (each named), 2 no pins file, no workflows, no PyYAML or a usage error.
"""
import fnmatch
import itertools
import os
import posixpath
import re
import sys

SETUP_JDK = "./.github/actions/setup-jdk"
SETUP_JAVA = "actions/setup-java"
MSYS2 = "msys2/setup-msys2"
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

# The third-party actions the workflows may use, owner/repo[/path] in lower case, at any ref. None of them gets a JDK;
# a new one is added in a reviewed change. actions/setup-java is here for setup-jdk's own use only.
ACTIONS = {
    "actions/checkout", "actions/download-artifact", "actions/cache", "actions/cache/restore", "actions/cache/save",
    "actions/upload-artifact", "actions/upload-pages-artifact", "actions/deploy-pages", "actions/setup-node",
    "gradle/actions/setup-gradle", MSYS2, SETUP_JAVA,
}
# A tripwire: env: names that point a tool at another JDK (any case)
ENV_DENY = re.compile(r"JAVA_HOME.*|JDK_HOME", re.I)

# A tripwire: command shapes that install or download a JDK, in lower case, within one command (no ; | or && before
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


def platform_of(label):
    """The platform a runner label runs on, or None for a label with no pins or one this can't place."""
    if not isinstance(label, str) or "${{" in label:
        return None
    for pattern, platform in RUNNERS:
        if fnmatch.fnmatchcase(label.strip().lower(), pattern):
            return platform
    return None


def tripwire(text):
    """The first TRIPWIRE shape in a shell script, its comments dropped, or None."""
    lines = []
    for line in text.replace("\\\n", " ").splitlines():
        if line.lstrip().startswith("#"):
            continue
        # a comment after code, when no quote follows it (a # in a quoted string is kept)
        lines.append(re.sub(r"\s#[^'\"]*$", "", line))
    low = "\n".join(lines).lower()
    return next((shape for shape, pattern in TRIPWIRE if pattern.search(low)), None)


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


def runners(job):
    """(labels, None) for the runner labels a job runs on: runs-on itself, or ${{ matrix.<key> }} resolved through the
    job's matrix; or (None, why) when runs-on can't be placed."""
    runs_on = job.get("runs-on")
    if not isinstance(runs_on, str):
        return None, repr(runs_on) if runs_on is not None else "(none)"
    m = MATRIX_REF.fullmatch(runs_on.strip())
    if not m:
        return [runs_on], None
    strategy = job.get("strategy")
    combos = matrix_combos(strategy.get("matrix")) if isinstance(strategy, dict) else None
    if not combos:
        return None, f"{runs_on.strip()}, with no matrix this can read"
    labels = [c.get(m.group(1)) for c in combos]
    bad = [v for v in labels if not isinstance(v, str)]
    if bad:
        return None, f"{runs_on.strip()}, whose value isn't one label in every combination ({bad[0]!r})"
    return list(dict.fromkeys(labels)), None


def with_of(step):
    """A step's with:, its keys read as GitHub reads them (any case), or None when it isn't a mapping."""
    with_ = step.get("with")
    if with_ is None:
        return {}
    if not isinstance(with_, dict):
        return None
    return {str(k).strip().lower(): v for k, v in with_.items()}


class Check:
    def __init__(self, pins, workflows):
        self.pins, self.workflows = pins, workflows
        self.actions = os.path.join(os.path.dirname(os.path.abspath(workflows)), "actions")
        self.errors = []
        self.checked = {}   # local action path -> its setup-jdk steps' versions (None while being checked)

    def err(self, path, msg, line=None):
        self.errors.append(f"::error file={path}{f',line={line}' if line else ''}::{msg}")

    def env(self, node, path, where):
        """The tripwire on env: (a workflow's, a job's or a step's): none of ENV_DENY's names set non-empty."""
        env = node.get("env")
        if env is None:
            return
        if not isinstance(env, dict):
            self.err(path, f"{where}: env: isn't a mapping this check can read")
            return
        for key, value in env.items():
            if ENV_DENY.fullmatch(str(key).strip()) and value not in ("", None):
                self.err(path, f"{where}: env: {key} points tools at another JDK: use {SETUP_JDK}")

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
    def steps(self, steps, path, where, in_setup_jdk=False):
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
            name = uses.split("@", 1)[0].lower()
            if uses == SETUP_JDK:
                with_ = with_of(step)
                version = with_.get("version") if with_ is not None else None
                if with_ is None:
                    self.err(path, f"{label}: setup-jdk's with: isn't a mapping")
                elif version is None or version == "":
                    self.err(path, f"{label} has a setup-jdk step with no version")
                elif isinstance(version, bool) or not MAJOR.fullmatch(str(version).strip()):
                    self.err(path, f"{label} asks setup-jdk for version {version!r}, not a major")
                else:
                    versions.append((str(version).strip(), label))
            elif uses.startswith("./"):
                versions += self.local_action(uses, path, label)
            elif uses.lower().startswith("docker://"):
                self.err(path, f"{label}: {uses}: a Docker image can hold any JDK; use {SETUP_JDK}")
            elif "@" not in uses:
                self.err(path, f"{label}: {uses}: not owner/repo[/path]@ref")
            elif name == SETUP_JAVA and not in_setup_jdk:
                self.err(path, f"{label} uses {SETUP_JAVA} directly: use {SETUP_JDK}")
            elif name == SETUP_JAVA:
                with_ = with_of(step)
                if with_ is None or with_.get("distribution") != "jdkfile":
                    self.err(path, f"{label}: {SETUP_JAVA} in setup-jdk must use distribution: jdkfile")
            elif name not in ACTIONS:
                self.err(path, f"{label}: {uses}: not on the list of actions that get no JDK; if it gets none, add it "
                               "to ACTIONS in a reviewed change (.github/scripts/jdk-pins-check.py)")
            elif name == MSYS2 and (with_ := with_of(step)):
                # the tripwire on msys2's package lists, read as pacman -S
                for key in ("install", "pacboy"):
                    value = with_.get(key)
                    if isinstance(value, str) and (shape := tripwire("pacman -S " + " ".join(value.split()))):
                        self.err(path, f"{label}: with: {key} gets a JDK outside {SETUP_JDK} ({shape}): use it")
        return versions

    def local_action(self, uses, path, label):
        """Checks the local action uses names (once), returning the setup-jdk versions its steps reach."""
        rel = uses[len(LOCAL_ACTIONS):] if uses.startswith(LOCAL_ACTIONS) else None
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
        self.env(doc, path, f)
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
            self.env(job, path, where)
            versions = self.steps(job.get("steps"), path, where)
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
        for f in sorted(os.listdir(self.workflows)):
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
    print(f"jdk-pins: {len(have)} pins, each used; every setup-jdk step's platforms pinned, every action allowed")
    return 0


try:
    import yaml
except ImportError:
    print("::error::jdk-pins-check.py needs PyYAML (python3-yaml)")
    sys.exit(2)

if __name__ == "__main__":
    sys.exit(main(sys.argv))
