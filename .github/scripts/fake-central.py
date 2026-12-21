#!/usr/bin/env python3
"""fake-central.py: a fake Central Portal, repo1.maven.org and GitHub artifacts API for the release workflow's
fake-Portal dry run (release.yml's fake_portal input, #1126), and the verdict on what that run did. Run it with
python3 -I. Standard library only; it listens on 127.0.0.1 alone and opens no other connection.

  start   --dir D --scenario S --version V   the stub, in the background (its pid in D/pid); waits until it listens,
                                            then writes CENTRAL_DRY_RUN, CENTRAL_PORTAL_URL, REPO1_URL and
                                            FAKE_CENTRAL_URL (for GITHUB_API_URL, which a step's env can't replace) to
                                            $GITHUB_ENV, or to stdout without one
  stop    --dir D                            stops it
  record  --dir D --job J --attempt N --status S   writes D/record.json: the job, its attempt and status, and the
                                            steps context ($STEPS, toJSON(steps)) its Central steps left
  verdict --scenario S --version V --records R --needs F [--jobs F] [--workflow F] [--log F] [--attempt N]
          [--summary F]
                                            what each job's Central steps answered (R: every record's folder, with
                                            its requests.jsonl), against what the scenario must give; the table to
                                            --summary ($GITHUB_STEP_SUMMARY); exit 1 when anything differs. --log
                                            (the publish job's log, which post-5xx must have) and --attempt (the
                                            verdict's own run attempt: post-5xx's re-run must have publish's record)
  serve   ...                                the stub itself, in the foreground (start runs it)

The stub, per scenario, for the Portal (published, status, upload) and repo1 (HEAD and GET):
  throttle   429 to everything (a Retry-After: 30 on every other Portal answer; repo1's have none)
  post-5xx   as happy, but the upload: the whole bundle is read, then 502 (and nothing is ever published)
  stall      the connection taken and the request read, then no answer until the client hangs up (logged then, as
             a stall-end: the verdict wants one in each job)
  garbage    the Portal answers 200 with a body that isn't JSON, or JSON of the wrong types; repo1 answers bytes
             that aren't HTTP at all
  happy      published is false for this release until its upload, which answers 201 and an id; then the deployment
             goes VALIDATING, PUBLISHING, PUBLISHED, and repo1 serves every file
In every scenario, for any version, repo1 serves the files in D/repo (natives-central.sh <natives> mirror puts the
jars Central really has there, in happy and post-5xx), and the Portal says published for what it serves. GitHub's
artifacts API is played faithfully in every scenario (so that the Portal's own answers are what each step meets): it
lists and serves D/artifacts/<name>/, which the job fills from this run's dryrun-<run id>-central-deployment-*
artifacts. An id kept in one of them is a deployment of this release that was uploaded (in another job or attempt).
Every request is logged to D/requests.jsonl (method, path, what it was, what it got, the body's length): the verdict
counts the uploads there.
"""
import argparse
import datetime
import http.server
import io
import json
import os
import re
import select
import signal
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
import zipfile
import zlib

SCENARIOS = ('throttle', 'post-5xx', 'stall', 'garbage', 'happy')
ID_RE = re.compile(r'^[0-9a-fA-F-]{8,64}$')


# --- the stub ----------------------------------------------------------------------------------------------------------
class Stub:
    def __init__(self, d, scenario, version):
        self.d, self.scenario, self.version = d, scenario, version
        self.lock = threading.Lock()
        self.count = 0
        self.uploaded = {}   # deployment id -> status asks so far
        self.released = False

    def log(self, **entry):
        entry['t'] = round(time.time(), 3)
        with self.lock, open(os.path.join(self.d, 'requests.jsonl'), 'a') as f:
            f.write(json.dumps(entry) + '\n')

    def next(self):
        with self.lock:
            self.count += 1
            return self.count

    def artifacts(self):
        """{name: folder} of the artifacts the job downloaded"""
        root = os.path.join(self.d, 'artifacts')
        if not os.path.isdir(root):
            return {}
        return {n: os.path.join(root, n) for n in sorted(os.listdir(root)) if os.path.isdir(os.path.join(root, n))}

    def kept_ids(self):
        ids = set()
        for name, folder in self.artifacts().items():
            f = os.path.join(folder, 'id')
            if name.endswith('central-deployment-%s-id' % self.version) and os.path.isfile(f):
                s = open(f).read().strip()
                if ID_RE.match(s):
                    ids.add(s)
        return ids

    def is_released(self):
        return self.scenario == 'happy' and (self.released or bool(self.kept_ids()))

    def repo_file(self, path):
        f = os.path.normpath(os.path.join(self.d, 'repo', path.lstrip('/')))
        root = os.path.join(self.d, 'repo') + os.sep
        return f if f.startswith(root) and os.path.isfile(f) else None


class Handler(http.server.BaseHTTPRequestHandler):
    stub = None   # set by serve

    def log_message(self, *args):
        pass

    def send(self, code, body=b'', headers=()):
        if isinstance(body, str):
            body = body.encode()
        try:
            self.send_response(code)
            for k, v in headers:
                self.send_header(k, v)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            if self.command != 'HEAD':
                self.wfile.write(body)
        except OSError:
            pass

    def read_body(self):
        n = int(self.headers.get('Content-Length') or 0)
        got = 0
        while got < n:
            chunk = self.rfile.read(min(1 << 20, n - got))
            if not chunk:
                break
            got += len(chunk)
        return got

    def stall(self):
        """The request is read; no answer until the client hangs up (or two hours pass). Anything more it sends is read
        and dropped, so that it can't keep the socket readable and spin this loop. True when it hung up."""
        end = time.time() + 7200
        while time.time() < end:
            r, _, _ = select.select([self.connection], [], [], 5)
            if r:
                try:
                    if not self.connection.recv(65536):
                        return True
                except OSError:
                    return True
        return False

    def handle_one(self):
        s = self.stub
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        length = self.read_body() if self.command == 'POST' else 0
        n = s.next()
        if u.path.startswith('/repos/'):
            kind = 'github-zip' if u.path.endswith('/zip') else 'github-list'
        elif u.path == '/api/v1/publisher/published':
            kind = 'portal-published'
        elif u.path == '/api/v1/publisher/status':
            kind = 'portal-status'
        elif u.path == '/api/v1/publisher/upload':
            kind = 'portal-upload'
        elif u.path.startswith('/maven2/'):
            kind = 'repo1'
        else:
            kind = 'other'

        def done(code, body=b'', headers=()):
            s.log(method=self.command, path=self.path, kind=kind, code=code, length=length)
            if code == 'stall':
                t0 = time.time()
                hung = self.stall()
                # what the verdict wants of a stall: the stub held the request until the client gave up on it
                s.log(method=self.command, path=self.path, kind='stall-end', code='hung up' if hung else 'held',
                      held=round(time.time() - t0, 1), length=0)
            elif code == 'raw':
                try:
                    self.wfile.write(body)
                except OSError:
                    pass
                self.close_connection = True
            else:
                self.send(code, body, headers)

        if kind.startswith('github'):
            return self.github(kind, u, q, done)
        if kind == 'other':
            return done(404, 'no such thing on the fake Central')
        sc = s.scenario
        if sc == 'throttle':
            ra = (('Retry-After', '30'),) if kind.startswith('portal') and n % 2 else ()
            return done(429, 'Too Many Requests (fake)', ra)
        if sc == 'stall':
            return done('stall')
        if sc == 'garbage':
            if kind == 'repo1':
                return done('raw', b'garbage, not HTTP\r\n\r\n')
            if kind == 'portal-published':
                bodies = ('<html>not JSON</html>', '{"published": "false"}', '{"published": null}', '[true]')
            elif kind == 'portal-status':
                bodies = ('<html>not JSON</html>', '{"deploymentName": "fornax4j-%s", "deploymentState": 7}' % s.version)
            else:
                bodies = ('{"deploymentId": "0123abcd-4567-89ef-0123-456789abcdef"}',)
            return done(200, bodies[n % len(bodies)], (('Content-Type', 'application/json'),))
        # happy and post-5xx
        if kind == 'portal-published':
            ns, name, ver = (q.get(k, [''])[0] for k in ('namespace', 'name', 'version'))
            there = ver == s.version and s.is_released()
            base = '/%s/%s/%s/%s-%s' % (ns.replace('.', '/'), name, ver, name, ver)
            there = there or any(s.repo_file(base + ext) for ext in ('.jar', '.pom'))
            return done(200, json.dumps({'published': there}), (('Content-Type', 'application/json'),))
        if kind == 'portal-upload':
            if sc == 'post-5xx':
                return done(502, 'Bad Gateway (fake)')
            dep = str(uuid.uuid4())
            with s.lock:
                s.uploaded[dep] = 0
                s.released = True
            return done(201, dep)
        if kind == 'portal-status':
            dep = q.get('id', [''])[0]
            with s.lock:
                known = dep in s.uploaded or (sc == 'happy' and dep in s.kept_ids())
                asks = s.uploaded.get(dep, 0) + 1
                if known:
                    s.uploaded[dep] = asks
            if not known:
                return done(404, 'no such deployment (fake)')
            state = ('VALIDATING', 'PUBLISHING', 'PUBLISHED')[min(asks, 3) - 1]
            return done(200, json.dumps({'deploymentId': dep, 'deploymentName': 'fornax4j-' + s.version,
                                         'deploymentState': state}), (('Content-Type', 'application/json'),))
        # repo1
        f = s.repo_file(u.path[len('/maven2'):])
        if f:
            return done(200, open(f, 'rb').read())
        if s.is_released():
            return done(200, b'fake file of a released deployment')
        return done(404, '')

    def github(self, kind, u, q, done):
        arts = self.stub.artifacts()
        if kind == 'github-list':
            name = q.get('name', [''])[0]
            items = [{'id': zlib.crc32(n.encode()), 'name': n, 'expired': False,
                      'workflow_run': {'id': 1, 'repository_id': 1, 'head_repository_id': 1}}
                     for n in arts if n == name]
            return done(200, json.dumps({'total_count': len(items), 'artifacts': items}),
                        (('Content-Type', 'application/json'),))
        aid = u.path.split('/')[-2]
        for n, folder in arts.items():
            if str(zlib.crc32(n.encode())) == aid:
                b = io.BytesIO()
                with zipfile.ZipFile(b, 'w') as z:
                    for f in sorted(os.listdir(folder)):
                        if os.path.isfile(os.path.join(folder, f)):
                            z.write(os.path.join(folder, f), f)
                return done(200, b.getvalue(), (('Content-Type', 'application/zip'),))
        return done(404, '')

    do_GET = do_POST = do_HEAD = handle_one


def serve(a):
    Handler.stub = Stub(a.dir, a.scenario, a.version)
    srv = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    srv.daemon_threads = True
    tmp = os.path.join(a.dir, 'port.tmp')
    with open(tmp, 'w') as f:
        f.write(str(srv.server_port))
    os.replace(tmp, os.path.join(a.dir, 'port'))
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
    srv.serve_forever()


def start(a):
    os.makedirs(os.path.join(a.dir, 'artifacts'), exist_ok=True)
    os.makedirs(os.path.join(a.dir, 'repo'), exist_ok=True)
    port = os.path.join(a.dir, 'port')
    if os.path.exists(port):
        os.remove(port)
    with open(os.path.join(a.dir, 'stub.log'), 'ab') as err:
        p = subprocess.Popen([sys.executable, '-I', os.path.abspath(__file__), 'serve', '--dir', a.dir,
                              '--scenario', a.scenario, '--version', a.version],
                             stdin=subprocess.DEVNULL, stdout=err, stderr=err, start_new_session=True)
    with open(os.path.join(a.dir, 'pid'), 'w') as f:
        f.write(str(p.pid))
    for _ in range(100):
        if os.path.exists(port):
            break
        if p.poll() is not None:
            sys.exit('fake-central.py: the stub exited (%s): see %s' % (p.returncode, os.path.join(a.dir, 'stub.log')))
        time.sleep(0.1)
    else:
        p.kill()
        sys.exit('fake-central.py: the stub did not listen within 10 s')
    url = 'http://127.0.0.1:' + open(port).read().strip()
    lines = ['CENTRAL_DRY_RUN=true', 'CENTRAL_PORTAL_URL=' + url, 'REPO1_URL=' + url + '/maven2', 'FAKE_CENTRAL_URL=' + url]
    env = os.environ.get('GITHUB_ENV')
    if env:
        with open(env, 'a') as f:
            f.write(''.join(l + '\n' for l in lines))
    else:
        print('\n'.join(lines))
    print('fake Central (%s) on %s, pid %d' % (a.scenario, url, p.pid), file=sys.stderr)


def stop(a):
    f = os.path.join(a.dir, 'pid')
    if not os.path.exists(f):
        return
    pid = int(open(f).read().strip())
    try:
        os.killpg(pid, signal.SIGTERM)
    except ProcessLookupError:
        pass
    for _ in range(50):
        try:
            os.kill(pid, 0)
        except ProcessLookupError:
            break
        try:   # our own child when start ran in this process tree's shell; else not ours to reap
            os.waitpid(pid, os.WNOHANG)
        except ChildProcessError:
            pass
        time.sleep(0.1)
    else:
        try:
            os.killpg(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    os.remove(f)


def record(a):
    steps = json.loads(os.environ.get('STEPS') or '{}')
    out = {'job': a.job, 'attempt': int(a.attempt), 'status': a.status, 'steps': steps}
    with open(os.path.join(a.dir, 'record.json'), 'w') as f:
        json.dump(out, f, indent=1)
    if not os.path.exists(os.path.join(a.dir, 'requests.jsonl')):
        open(os.path.join(a.dir, 'requests.jsonl'), 'w').close()


# --- the verdict -------------------------------------------------------------------------------------------------------
CENTRAL_JOBS = ('natives-central', 'onnxruntime-central', 'ffmpeg-central')
CANT = "can't tell"


def step_result(steps, sid, word):
    """What step <sid> ended with: skipped, its answer (<word> output), can't tell, or 'stopped (exit N)'"""
    st = steps.get(sid)
    if not st or st.get('outcome') in (None, 'skipped'):
        return 'skipped'
    outs = st.get('outputs') or {}
    if st.get('outcome') == 'success':
        return outs.get(word) or ('passed' if word == '-' else 'no answer')
    ex = outs.get('exit', '')
    if ex and ex != '2':
        return 'stopped (exit %s)' % ex
    return CANT


def held_to_hang_up(reqs):
    """yes when the stub logged a stall it held until the client hung up (not one it ended itself)"""
    return 'yes' if any(q.get('kind') == 'stall-end' and q.get('code') == 'hung up' for q in reqs) else 'no'


def workflow_timeouts(path):
    """{job id: (display-name regex, {step name: timeout minutes})} from release.yml, read line by line"""
    jobs, job, step = {}, None, None
    lines = open(path).read().splitlines()
    in_jobs = False

    def close():
        if job and step and step.get('timeout'):
            name = step.get('name') or ('Run ' + step['run'] if step.get('run') else None)
            if name:
                jobs[job][1][name] = step['timeout']

    for line in lines:
        if line == 'jobs:':
            in_jobs = True
            continue
        if not in_jobs:
            continue
        m = re.match(r'^  ([A-Za-z0-9_-]+):\s*$', line)
        if m:
            close()
            job, step = m.group(1), None
            jobs[job] = [re.compile('^' + re.escape(job) + '$'), {}]
            continue
        if job is None:
            continue
        m = re.match(r'^    name: (.*)$', line)
        if m and step is None:
            pat = re.escape(m.group(1).strip())
            pat = re.sub(r'\\\$\\\{\\\{.*?\\\}\\\}', '.*', pat)
            jobs[job][0] = re.compile('^' + pat + '$')
            continue
        m = re.match(r'^      - (.*)$', line)
        if m:
            close()
            step = {}
            line = '        ' + m.group(1)
        if step is None:
            continue
        m = re.match(r'^        (name|run|timeout-minutes): (.*)$', line)
        if m:
            k, v = m.group(1), m.group(2).strip()
            if k == 'timeout-minutes':
                step['timeout'] = int(v) if v.isdigit() else None
            elif k == 'run' and v not in ('|', '>-', '>'):
                step['run'] = v
            elif k == 'name':
                step['name'] = v
    close()
    return {k: (v[0], v[1]) for k, v in jobs.items()}


def verdict(a):
    rows, bad = [], []

    def check(where, what, want, got):
        ok = got in want if isinstance(want, (tuple, list, set)) else got == want
        w = ' or '.join(want) if isinstance(want, (tuple, list, set)) else want
        rows.append((where, what, w, got, 'ok' if ok else 'DIFFERS'))
        if not ok:
            bad.append('%s, %s: wanted %s, got %s' % (where, what, w, got))

    needs = json.load(open(a.needs))
    records = {}   # job -> {attempt: record}
    posts = {}     # attempt -> uploads
    for folder in sorted(os.listdir(a.records)):
        p = os.path.join(a.records, folder)
        if not os.path.isfile(os.path.join(p, 'record.json')):
            continue
        r = json.load(open(os.path.join(p, 'record.json')))
        reqs = []
        if os.path.isfile(os.path.join(p, 'requests.jsonl')):
            reqs = [json.loads(l) for l in open(os.path.join(p, 'requests.jsonl')) if l.strip()]
        r['requests'] = reqs
        records.setdefault(r['job'], {})[r['attempt']] = r
        up = sum(1 for q in reqs if q.get('kind') == 'portal-upload' and q.get('method') == 'POST')
        posts[r['attempt']] = posts.get(r['attempt'], 0) + up
    latest = {j: rs[max(rs)] for j, rs in records.items()}
    sc = a.scenario
    failing = sc in ('throttle', 'stall', 'garbage')

    for j in CENTRAL_JOBS:
        r = latest.get(j)
        if not r:
            check(j, 'its record', 'kept', 'none')
            continue
        st = r['steps']
        real = (needs.get(j, {}).get('outputs') or {}).get('on_central', '')
        # the answers below are the stub's: a step that failed before asking it (a refused setting) can't pass as can't tell
        kinds = {q.get('kind') for q in r['requests']}
        check(j, "the stub's Portal was asked", 'yes', 'yes' if 'portal-published' in kinds else 'no')
        # the check always asks repo1 (a jar or a 404 per platform): the real one would give the real check's answer too
        check(j, "the stub's repo1 was asked", 'yes', 'yes' if 'repo1' in kinds else 'no')
        if sc == 'stall':
            check(j, 'the stub held a request until the client hung up', 'yes', held_to_hang_up(r['requests']))
        if failing:
            check(j, 'the Portal (natives-central.sh portal)', CANT, step_result(st, 'fake_portal', 'answer'))
            check(j, 'what any run kept (state-fetch)', 'none', step_result(st, 'fake_kept', 'kept'))
            check(j, 'the check (repo1)', CANT, step_result(st, 'fake_check', 'on_central'))
        else:
            check(j, 'the Portal (natives-central.sh portal)', 'yes' if real == 'true' else 'no',
                  step_result(st, 'fake_portal', 'answer'))
            check(j, 'what any run kept (state-fetch)', 'none', step_result(st, 'fake_kept', 'kept'))
            check(j, 'the check (repo1), as the real one', real or '(the real check gave none)',
                  step_result(st, 'fake_check', 'on_central'))

    pub = records.get('publish', {})
    result = (needs.get('publish') or {}).get('result', 'missing')
    total = sum(posts.values())
    if not pub:
        check('publish', 'its record', 'kept', 'none')
    for att in sorted(pub):
        st = pub[att]['steps']
        where = 'publish (attempt %d)' % att
        ups = posts.get(att, 0)
        first = att == min(pub)
        asked = any(str(q.get('kind', '')).startswith('portal-') for q in pub[att]['requests'])
        check(where, "the stub's Portal was asked", 'yes', 'yes' if asked else 'no')
        if sc == 'stall':
            check(where, 'the stub held a request until the client hung up', 'yes', held_to_hang_up(pub[att]['requests']))
        if failing:
            check(where, 'state-fetch', 'none', step_result(st, 'state', 'answer'))
            check(where, 'prepare', CANT, step_result(st, 'prepare', 'answer'))
            check(where, 'the upload step', 'skipped', step_result(st, 'central', 'answer'))
            check(where, 'upload POSTs', '0', str(ups))
        elif sc == 'post-5xx' and first:
            check(where, 'state-fetch', 'none', step_result(st, 'state', 'answer'))
            check(where, 'prepare', 'absent', step_result(st, 'prepare', 'answer'))
            check(where, 'publish (the upload)', CANT, step_result(st, 'central', 'answer'))
            check(where, 'upload POSTs', '1', str(ups))
        elif sc == 'post-5xx':
            check(where, 'state-fetch (finds the intent)', 'found', step_result(st, 'state', 'answer'))
            check(where, 'prepare (intent without id)', CANT, step_result(st, 'prepare', 'answer'))
            check(where, 'the upload step', 'skipped', step_result(st, 'central', 'answer'))
            check(where, 'upload POSTs', '0', str(ups))
        else:
            check(where, 'state-fetch', 'none' if first else 'found', step_result(st, 'state', 'answer'))
            check(where, 'prepare', 'absent' if first else 'deployment', step_result(st, 'prepare', 'answer'))
            check(where, 'publish', ('publishing', 'published'), step_result(st, 'central', 'answer'))
            check(where, 'Maven Central took it', 'passed', step_result(st, 'took', '-'))
            check(where, 'upload POSTs', '1' if first else '0', str(ups))
    check('publish', 'upload POSTs in all attempts', '1' if sc in ('post-5xx', 'happy') else '0', str(total))
    check('publish', 'the job', 'success' if sc == 'happy' else 'failure', result)
    if sc == 'post-5xx' and a.attempt > 1:
        # the re-run's own checks above (prepare finds the intent, no POST) only with its record
        check('publish', 'a record of the re-run (attempt 2 or later)', 'kept', 'kept' if pub and max(pub) > 1 else 'none')
    if sc == 'post-5xx':
        text = open(a.log, errors='replace').read() if a.log else ''
        guidance = 'Deployments, find the deployments named fornax4j-%s' % a.version
        check('publish', "the log's intent-without-id guidance", 'there', 'there' if guidance in text else 'missing')
        if len(pub) > 0 and max(pub) == 1:
            check('publish', 'the log says the upload is not sent again', 'there',
                  'there' if 'It is not sent again' in text else 'missing')

    vr = (needs.get('verify-central') or {}).get('result', 'missing')
    if sc == 'happy':
        r = latest.get('verify-central')
        st = r['steps'] if r else {}
        check('verify-central', 'state-fetch', 'found', step_result(st, 'state', 'answer'))
        check('verify-central', 'the Portal (await-published)', 'published', step_result(st, 'portal', 'answer'))
        check('verify-central', 'repo1 (await-served)', 'served', step_result(st, 'served', 'answer'))
        check('verify-central', 'Is it on Maven Central?', 'passed', step_result(st, 'onc', '-'))
        check('verify-central', 'the job', 'success', vr)
    else:
        check('verify-central', 'the job (runs only after publish passed)', 'skipped', vr)

    # every Central step ended on its own, inside its timeout-minutes (stall's point, checked in every scenario)
    if a.jobs and a.workflow:
        jobs = json.load(open(a.jobs)).get('jobs', [])
        wf = workflow_timeouts(a.workflow)
        want = ('natives-central', 'onnxruntime-central', 'ffmpeg-central', 'publish', 'verify-central')
        longest = []
        for jb in jobs:
            ids = [k for k in want if k in wf and wf[k][0].match(jb.get('name', ''))]
            if not ids:
                continue
            timeouts = wf[ids[0]][1]
            for s in jb.get('steps') or []:
                t = timeouts.get(s.get('name'))
                if not t or not s.get('started_at') or not s.get('completed_at'):
                    continue
                secs = _secs(s['completed_at']) - _secs(s['started_at'])
                ok = s.get('conclusion') != 'cancelled' and secs < t * 60 - 5
                longest.append((ids[0], s['name'], secs, t, ok))
        for jid, name, secs, t, ok in longest:
            check(jid, '%s: ended by itself within its %d min (took %d s)' % (name, t, secs), 'yes', 'yes' if ok else 'no')
        if sc == 'stall':
            # each job's, as a display name the reader above misses would leave that job's steps untimed
            for jid in ('natives-central', 'onnxruntime-central', 'ffmpeg-central', 'publish'):
                n = sum(1 for x in longest if x[0] == jid)
                check(jid, 'Central steps timed', 'at least one', 'at least one' if n else 'none')

    out = ['### Fake Portal: %s (Fornax4j %s)' % (sc, a.version), '',
           '| Job | Step | Expected | Got | |', '|---|---|---|---|---|']
    for where, what, w, got, ok in rows:
        out.append('| %s | %s | %s | %s | %s |' % (where, what, w, got, ok))
    out.append('')
    out.append('**%s**' % ('As expected.' if not bad else 'DIFFERS from what %s must give: %d.' % (sc, len(bad))))
    text = '\n'.join(out) + '\n'
    if a.summary:
        with open(a.summary, 'a') as f:
            f.write(text)
    print(text)
    for b in bad:
        print('::error::fake Portal (%s): %s' % (sc, b.replace('::', ': :')))
    sys.exit(1 if bad else 0)


def _secs(t):
    return datetime.datetime.fromisoformat(t.replace('Z', '+00:00')).timestamp()


def main():
    p = argparse.ArgumentParser(prog='fake-central.py')
    sub = p.add_subparsers(dest='cmd', required=True)
    for name in ('serve', 'start'):
        s = sub.add_parser(name)
        s.add_argument('--dir', required=True)
        s.add_argument('--scenario', required=True, choices=SCENARIOS)
        s.add_argument('--version', required=True)
    s = sub.add_parser('stop')
    s.add_argument('--dir', required=True)
    s = sub.add_parser('record')
    s.add_argument('--dir', required=True)
    s.add_argument('--job', required=True)
    s.add_argument('--attempt', required=True)
    s.add_argument('--status', required=True)
    s = sub.add_parser('verdict')
    s.add_argument('--scenario', required=True, choices=SCENARIOS)
    s.add_argument('--version', required=True)
    s.add_argument('--records', required=True)
    s.add_argument('--needs', required=True)
    s.add_argument('--jobs')
    s.add_argument('--workflow')
    s.add_argument('--log')
    s.add_argument('--attempt', type=int, default=1)
    s.add_argument('--summary')
    a = p.parse_args()
    if getattr(a, 'version', None) is not None and not re.match(r'^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$', a.version):
        sys.exit('fake-central.py: not a version')
    {'serve': serve, 'start': start, 'stop': stop, 'record': record, 'verdict': verdict}[a.cmd](a)


if __name__ == '__main__':
    main()
