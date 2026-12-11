#!/usr/bin/env python3
"""Tests TryModel.java, the wrapper and the star note with fakes: no models, no network beyond loopback."""
import json, os, pathlib, shutil, subprocess, sys, tempfile, threading, time, unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
ROOT = pathlib.Path(__file__).resolve().parent.parent / "fornax4j"
RUNNER = ROOT / "skills/try-model/TryModel.java"
TOOLS = [{"type": "function", "function": {"name": "w", "parameters": {"type": "object", "required": ["city"],
    "properties": {"city": {"type": "string"}, "n": {"type": "integer"}, "unit": {"type": "string", "enum": ["c", "f"]}},
    "additionalProperties": False}}}, {"type": "function", "function": {"name": "x", "parameters": {"type": "object"}}}]
TMP = tempfile.TemporaryDirectory(); tempfile.tempdir = TMP.name
CLS = os.environ.get("TRY_MODEL_CLASSES") or TMP.name + "/cls"
if "TRY_MODEL_CLASSES" not in os.environ: subprocess.run(["javac", "-nowarn", "-d", CLS, str(RUNNER)], check=True)
JAVA = ["java", "-Xmx256m", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-cp", CLS, "TryModel"]
seen, script, auth = [], [], []

def call(name="w", **args): return {"id": "c", "type": "function", "function": {"name": name, "arguments": json.dumps(args)}}
def say(content="", calls=None, finish=None, status=200, raw=None, sleep=0):
    m = {"role": "assistant", "content": content}
    if calls: m["tool_calls"] = calls
    return dict(status=status, sleep=sleep, body=raw if raw is not None else json.dumps({"choices": [{"message": m,
        "finish_reason": finish or ("tool_calls" if calls else "stop")}], "usage": {"completion_tokens": 3}}))

class Fake(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_POST(self):
        auth.append((self.path, self.headers.get("Authorization"))); seen.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        r = script.pop(0); time.sleep(r["sleep"]); b = r["body"].encode()
        try:
            self.send_response(r["status"]); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
        except BrokenPipeError: pass

class Runner(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.s = ThreadingHTTPServer(("127.0.0.1", 0), Fake); threading.Thread(target=cls.s.serve_forever, daemon=True).start()
    def go(self, steps, replies, runs=1, extra=(), case=None, env={}, **suite):
        seen.clear(); script[:] = replies
        d = pathlib.Path(tempfile.mkdtemp()); case = {"id": "a", "user": "hi", "steps": steps, **(case or {})}; case = {k: v for k, v in case.items() if v is not ...}
        (d/"c.json").write_text(json.dumps({"tools": TOOLS, "cases": [case], **suite}))
        p = subprocess.run([*JAVA, str(d/"c.json"), "--model", "m", "--runs", str(runs), "--out", str(d/"o"),
            "--base-url", f"http://127.0.0.1:{self.s.server_port}/v1", *extra], capture_output=True, text=True, timeout=60, env={**os.environ, **env})
        self.d, self.p, self.report = d, p, (d/"o/report.md").read_text() if (d/"o/report.md").exists() else ""
        if p.returncode == 2: return "USAGE", p.stderr
        r = json.loads((d/"o/results.json").read_text())["results"]
        self.results = r
        return r[0]["outcome"], r[0]["why"]
    def expect(self, outcome, steps, *replies, why="", **kw):
        o, w = self.go(steps, list(replies), **kw); self.assertEqual(o, outcome, w); self.assertIn(why, w)
    W = [{"calls": [{"name": "w", "args": {"city": "X"}}]}]
    def test_right_call(self): self.expect("PASS", self.W, say(calls=[call(city="X", n=1)]))
    def test_wrong_arg(self): self.expect("FAIL", self.W, say(calls=[call(city="Y")]), why="expected")
    def test_half_an_emoji(self):
        # cut in two by the clip, and sent as half of one, in a run whose successor must still be saved
        for text in ("a" * 299 + "\U0001F600 bye", "\ud83d"):
            o, w = self.go([{"no_calls": True, "matches": "^zz$"}], [say(text), say("zz")], runs=2); self.assertEqual(o, "FAIL", w)
            self.assertEqual([r["outcome"] for r in self.results], ["FAIL", "PASS"]); self.assertNotIn("Unfinished", self.report)
    def test_wrong_tool(self): self.expect("FAIL", self.W, say(calls=[call("x")]))
    def test_wrong_tool_without_args(self): self.expect("FAIL", [{"calls": [{"name": "w"}]}], say(calls=[call("x")]))
    def test_unknown_tool(self): self.expect("FAIL", self.W, say(calls=[call("zz", city="X")]), why="isn't among")
    def test_no_call_made(self): self.expect("FAIL", self.W, say("sunny"), why="expected 1 calls")
    def test_extra_call(self): self.expect("FAIL", self.W, say(calls=[call(city="X"), call(city="X")]))
    def test_missing_required(self): self.expect("FAIL", [{"calls": [{"name": "w"}]}], say(calls=[call()]), why="lacks city")
    def test_wrong_type(self): self.expect("FAIL", self.W, say(calls=[call(city="X", n="1")]), why="integer")
    def test_fraction_is_no_integer(self): self.expect("FAIL", self.W, say(calls=[call(city="X", n=1.5)]))
    def test_whole_float_is_integer(self): self.expect("PASS", self.W, say(calls=[call(city="X", n=10.0)]))
    def test_enum(self): self.expect("FAIL", self.W, say(calls=[call(city="X", unit="k")]), why="isn't one of")
    def test_unknown_arg(self): self.expect("FAIL", self.W, say(calls=[call(city="X", z=1)]), why="unknown z")
    def test_bad_json_args(self):
        c = call(); c["function"]["arguments"] = "{oops"; self.expect("FAIL", self.W, say(calls=[c]), why="aren't JSON")
    def test_any_order_pairing(self):  # a greedy pairing of the first want with the first call would fail this
        s = [{"calls": [{"name": "w"}, {"name": "w", "args": {"city": "X"}}]}]
        self.expect("PASS", s, say(calls=[call(city="X"), call(city="Y")]))
    def test_one_call_cannot_count_twice(self):
        s = [{"calls": [{"name": "w", "args": {"city": "X"}}] * 2}]; self.expect("FAIL", s, say(calls=[call(city="X"), call(city="Y")]))
    def test_absent(self):
        s = [{"calls": [{"name": "w", "args": {"city": {"$any": True}, "n": {"$absent": True}}}]}]
        self.expect("PASS", s, say(calls=[call(city="X")])); self.expect("FAIL", s, say(calls=[call(city="X", n=1)]))
    def test_one_of(self):
        s = [{"calls": [{"name": "w", "args": {"city": {"$one_of": ["A", {"$matches": "^B"}]}}}]}]
        self.expect("PASS", s, say(calls=[call(city="Bb")])); self.expect("FAIL", s, say(calls=[call(city="C")]))
    def test_no_calls(self): self.expect("FAIL", [{"no_calls": True}], say(calls=[call(city="X")]), why="should call nothing")
    def test_text(self):
        self.expect("PASS", [{"contains": ["RAIN"], "not_contains": ["snow"], "matches": "a.n"}], say("rain\n"))
        self.expect("FAIL", [{"not_contains": ["Snow"]}], say("snow")); self.expect("FAIL", [{"matches": "^q"}], say("rain"))
    def test_json(self):
        s = [{"json": {"a": 1, "l": [{"b": None}]}}]
        self.expect("PASS", s, say('{"a":1.0,"l":[{"b":null,"c":2}]}')); self.expect("FAIL", s, say('{"a":2,"l":[{"b":null}]}'))
        self.expect("FAIL", s, say("sure! {}"), why="isn't JSON")
    def test_second_step_gets_result(self):
        s = [dict(self.W[0], results={"w": {"error": "down\n\"q\""}}), {"contains": ["down"]}]
        self.expect("PASS", s, say(calls=[call(city="X")]), say("it's down"))
        t = seen[1]["messages"][-1]; self.assertEqual((t["role"], t["tool_call_id"], json.loads(t["content"])["error"]), ("tool", "c", 'down\n"q"'))
    def test_unicode_round_trip(self): self.expect("PASS", [{"contains": ["Zoë 🦊"]}], say("Zoë 🦊"))
    def test_raw_unicode(self): self.expect("PASS", [{"contains": ["🦊"]}], say(raw='{"choices":[{"message":{"content":"🦊"},"finish_reason":"stop"}]}'))
    def test_truncated(self): self.expect("UNKNOWN", [{"no_calls": True}], say("a", finish="length"), why="cut off")
    def test_unparsed_call(self): self.expect("UNKNOWN", [{"no_calls": True}], say('<tool_call>{"name":'), why="wasn't parsed")
    def test_http_error(self): self.expect("UNKNOWN", self.W, say(status=500, raw="boom"), why="HTTP 500")
    def test_garbage(self): self.expect("UNKNOWN", self.W, say(raw="<html>"))
    def test_no_choices(self): self.expect("UNKNOWN", self.W, say(raw='{"choices":[]}'))
    def test_timeout(self): self.expect("UNKNOWN", self.W, say("late", sleep=2.5), extra=("--timeout", "1"), why="within 1 s")
    def test_seeds_and_request(self):
        self.expect("PASS", [{"no_calls": True}], say("a"), say("b"), runs=2, request={"temperature": 0, "top_k": 3})
        self.assertEqual([(x["seed"], x["top_k"]) for x in seen], [(1000, 3), (1001, 3)])
        self.assertIn("count them as one run", self.report); self.assertIn("2 of 2", self.report); self.assertEqual(self.p.returncode, 0)
    def test_failure_exit_and_unknown_counted_apart(self):
        self.expect("PASS", [{"contains": ["a"]}], say("a"), say("b"), say(status=500, raw=""), runs=3)
        self.assertIn("1 of 3 (1 unknown)", self.report); self.assertIn("read the passes", self.report); self.assertEqual(self.p.returncode, 1)
    def test_no_verdict_on_odd_replies(self):
        n = [{"no_calls": True}]
        for r in (say(""), say(None), say("x", finish="content_filter"), say("", finish="tool_calls"), say("I'll do that.", finish="tool_calls"),
                  say(raw='{"choices":[{"message":{"content":"ok","function_call":{"name":"w","arguments":"{}"}},"finish_reason":"stop"}]}'), say(raw='{"choices":[{}]}'),
                  say('{"name": "w", "parameters": {}}'), say("<｜tool▁calls▁begin｜>"), say("```tool_code\nw()"), say("<function_call>")):
            self.expect("UNKNOWN", n, r)
        self.expect("UNKNOWN", self.W, say("<tool_call>", calls=[call(city="X")]))
    def test_argument_shapes(self):
        c = call("x"); c["function"]["arguments"] = ""; self.expect("PASS", [{"calls": [{"name": "x"}]}], say(calls=[c]))
        c = call(); c["function"]["arguments"] = {"city": "X"}; self.expect("PASS", self.W, say(calls=[c]))
    def test_parts_and_inline_thinking(self):
        self.expect("PASS", [{"contains": ["hi"]}], say([{"type": "text", "text": "hi"}]))
        self.expect("FAIL", [{"contains": ["plan"]}], say("<think>plan</think>ok"))
    def test_more_unparsed_calls(self):
        for s in ('{"arguments":{},"name":"w"}', '{"function":"w","arguments":{}}', '{"tool":"w","args":{}}', '[w(city="X")]', "<|channel|>commentary to=functions.w",
                  'w[ARGS]{"city":"X"}', 'Action: w\nAction Input: {}', '>>>w\n{"city":"X"}', 'call:w{city:X}', 'w {"city":"X"}', '<｜DSML｜function_calls>', '<invoke name="w">', "<start_function_call>", "[TOOL_CALLS]", "<function=q>", "<|python_tag|>q", '{"name":"w","id":1,"arguments":{}}', '{"name":"q","arguments":{}}'):
            self.expect("UNKNOWN", [{"not_called": ["x"]}], say(s))
    def test_json_answer_without_tools_is_no_call(self):
        self.expect("PASS", [{"json": {"name": "w"}}], say('{"name":"w","arguments":{}}'), tools=[])
    def test_thinking_ends(self):
        self.expect("FAIL", [{"contains": ["Thursday"]}], say("Thursday?</think>lost"))
        self.expect("UNKNOWN", [{"contains": ["Thursday"]}], say("<think>Thursday?"), why="isn't closed")
    def test_case_overrides(self):
        other = [{"type": "function", "function": {"name": "q"}}]
        self.expect("PASS", [{"calls": [{"name": "q"}]}], say(calls=[call("q")]), system="S", request={"temperature": 1, "top_p": 1},
            case={"system": "C", "tools": other, "request": {"temperature": 0.5}, "user": ..., "messages": [{"role": "user", "content": "one"}, {"role": "user", "content": "two"}]})
        b = seen[0]; self.assertEqual(([m["content"] for m in b["messages"]], b["tools"], b["temperature"], b["top_p"]), (["C", "one", "two"], other, 0.5, 1))
    def test_string_result_is_sent_as_is(self):
        self.go([dict(self.W[0], results={"w": "plain"}), {"contains": ["a"]}], [say(calls=[call(city="X")]), say("a")]); self.assertEqual(seen[1]["messages"][-1]["content"], "plain")
    def test_key_and_url(self):
        k = "".join(map(chr, range(33, 127))); auth.clear(); self.go([{"no_calls": True}], [say("a")], env={"TRY_MODEL_API_KEY": k}); self.assertEqual(auth, [("/v1/chat/completions", "Bearer " + k)])
    def test_key_that_cannot_be_sent(self):
        for k in ("sk-a\nMARKER", "sk-a\rMARKER", "\ufeffMARKER", "\u201cMARKER\u201d", "MARKER\n", "MARKER x", "a\x1bMARKER", "a\x07MARKER", "MARKER\x7f", "a\x85MARKER", "a\x9bMARKER", "MARKER\xe9"):
            with self.subTest(repr(k)):
                auth.clear(); o, w = self.go([{"no_calls": True}], [say("a")], env={"TRY_MODEL_API_KEY": k, "LC_ALL": "C.UTF-8"})
                self.assertEqual((o, auth), ("USAGE", []))
                self.assertIn("TRY_MODEL_API_KEY", w); self.assertFalse((self.d/"o").exists())   # so the same command works once the key is right
                self.assertNotIn("MARKER", self.p.stdout + self.p.stderr + self.report)
    def test_stops_at_the_failed_step(self):
        self.expect("FAIL", [dict(self.W[0]), {"contains": ["a"]}], say(calls=[call(city="Y")]), say("a")); self.assertEqual(len(seen), 1)
    def test_unknown_alone_is_no_success(self):
        self.expect("UNKNOWN", [{"no_calls": True}], say("")); self.assertEqual(self.p.returncode, 1)
    def test_hash_is_of_the_file(self):
        a = self.go([{"contains": ["a"]}], [say("a")]) and self.report.split("sha256 ")[1][:16]; b = self.go([{"contains": ["b"]}], [say("b")]) and self.report.split("sha256 ")[1][:16]
        self.assertNotEqual(a, b)
    def test_additional_properties(self):
        for extra, good in (({}, True), ({"additionalProperties": True}, True), ({"additionalProperties": False}, False), ({"additionalProperties": False, "patternProperties": {"z": {}}}, True), ({"additionalProperties": False, "properties": {"z": True}}, True)):
            tools = [{"type": "function", "function": {"name": "w", "parameters": {"type": "object", **extra}}}]
            self.expect("PASS" if good else "FAIL", [{"calls": [{"name": "w"}]}], say(calls=[call(z=1)]), tools=tools)
    def test_nested_enum(self):
        tools = [{"type": "function", "function": {"name": "w", "parameters": {"type": "object", "properties": {"v": {"enum": [[1], {"a": 1, "b": [2]}, {"n": None}]}}}}}]
        for v, good in (([1.0], 1), ({"a": 1.0, "b": [2.0]}, 1), ([1, 2], 0), ({"a": 1}, 0), ({"a": 1, "b": [3]}, 0), ({"a": 1, "c": [2]}, 0), ({"m": None}, 0)):
            self.expect("PASS" if good else "FAIL", [{"calls": [{"name": "w"}]}], say(calls=[call(v=v)]), tools=tools)
    def test_matchers(self):
        for want, got, good in ((["a", "b"], ["a", "b"], 1), (["a", "b"], ["a", "c"], 0), (["a"], ["a", "b"], 0), ({"$unordered": ["a"]}, ["a", "a"], 0), ({"$unordered": ["a", "a"]}, ["a", "b"], 0),
                ({"$unordered": [{"$any": True}, "a"]}, ["a", "b"], 1), ({"$any": True}, None, 0), ({"$any": True}, 0, 1), ({"$absent": True}, None, 1), ({"$absent": True}, 1, 0), (None, None, 1),
                ({"$one_of": [1, {"$absent": True}]}, None, 1), ({"$matches": "a.b"}, "a\nb", 1), ({"$matches": "1"}, 1, 0), ({"a": 1}, [1], 0), ({"a": 1}, {"a": 1, "b": 2}, 1)):
            self.expect("PASS" if good else "FAIL", [{"json": {"v": want}}], say(json.dumps({"v": got})))
        for want, good in (({"$any": True}, 0), ({"$absent": True}, 1), (None, 0), ({"$one_of": [1, {"$absent": True}]}, 1)): self.expect("PASS" if good else "FAIL", [{"json": {"v": want}}], say("{}"))
    def test_strict_json(self):
        for s in ('{"a":1,"a":1}', '{"a":1} x', '{"a":1,"b":"x\ny"}', '{"a":01}', "{'a':1}", '{"a":1,}'): self.expect("FAIL", [{"json": {"a": 1}}], say(s), why="isn't JSON")
        self.expect("PASS", [{"json": {"a": 1}}], say('{"a":1,"b":[' + ",".join(["[]"] * 500) + "]}"))
    def test_later_not_contains(self): self.expect("FAIL", [{"not_contains": ["q", "a"]}], say("a"))
    def test_matches_spans_lines(self): self.expect("PASS", [{"matches": "a.b"}], say("a\nb"))
    def test_not_called(self):
        s = [{"not_called": ["x"]}]
        self.expect("FAIL", s, say(calls=[call("x")]), why="mustn't"); self.expect("PASS", s, say(calls=[call(city="X")]))
    def test_unordered_and_nested_numbers(self):
        s = [{"json": {"l": {"$unordered": [1, {"a": 2}]}}}]
        self.expect("PASS", s, say('{"l":[{"a":2.0},1.0]}')); self.expect("FAIL", s, say('{"l":[1,1]}'))
    def test_types(self):
        for t, good, bad in (("string", "a", 1), ("number", 1.5, "1"), ("boolean", False, 0), ("object", {}, []), ("array", [], {}), ("null", None, 0), (["string", "null"], None, 1)):
            tools = [{"type": "function", "function": {"name": "w", "parameters": {"type": "object", "properties": {"v": {"type": t}}}}}]
            s = [{"calls": [{"name": "w"}]}]
            self.expect("PASS", s, say(calls=[call(v=good)]), tools=tools); self.expect("FAIL", s, say(calls=[call(v=bad)]), tools=tools)
        tools = [{"type": "function", "function": {"name": "w", "parameters": {"type": "object", "properties": {"v": {"type": "array", "items": {"type": "integer"}}}}}}]
        self.expect("FAIL", [{"calls": [{"name": "w"}]}], say(calls=[call(v=[1, "2"])]), tools=tools)
    def test_request_building(self):
        self.expect("PASS", [dict(self.W[0]), {"contains": ["ok"]}], say(calls=[call(city="X")]), say("ok"), system="SYS")
        self.assertEqual([m["role"] for m in seen[1]["messages"]], ["system", "user", "assistant", "tool"])
        self.assertEqual((seen[0]["messages"][0]["content"], seen[0]["tools"], seen[1]["messages"][3]["content"]), ("SYS", TOOLS, '{"ok":true}'))
    def test_bombs_do_not_stop_the_trial(self):
        self.expect("UNKNOWN", [{"matches": "(a|b)*c"}], say("ab" * 20000), say("c"), runs=2)
        self.assertEqual(self.results[1]["outcome"], "PASS")
        self.go([{"json": {}}], [say("[" * 20000)]); self.assertNotEqual(self.results[0]["outcome"], "PASS")
        self.expect("UNKNOWN", [{"matches": "^(a+)+\\1z$"}], say("a" * 40 + "b"), why="over 5 s")
    def test_later_contains(self): self.expect("FAIL", [{"contains": ["a", "zz"]}], say("a"), why="zz")
    def test_refuses_bad_suites(self):
        for st in ({"matches": ["z"]}, {"contains": [""]}, {"no_calls": "true", "contains": ["a"]}, {"calls": [{"name": "nope"}]},
                   {"no_calls": True, "results": {"nope": 1}}, {"json": {"a": {"$match": "x"}}}, {"json": {"a": {"$matches": "("}}},
                   {"json": {"a": {"$any": False}}}, {"not_called": ["nope"]}, {"matches": "("}, {"calls": [{"name": "w"}], "no_calls": True}):
            self.expect("USAGE", [st])
        for k in ("model", "seed", "stream", "tools", "messages", "n"): self.expect("USAGE", [{"no_calls": True}], request={k: 1}, why=k)
        self.expect("USAGE", [{"no_calls": True}], request={"tool_choice": "required"}, why="forces")
    def test_refuses_bad_cases(self):
        n = [{"no_calls": True}]
        for st, case in ((n, {"user": ...}), (n, {"messages": [{"role": "user", "content": "x"}]}), (n, {"user": ["x"]}), (n, {"user": ..., "messages": []}), ([], {}), (n, {"bad": 1}), (n, {"id": ...}),
                (n, {"id": 3}), ([{"calls": [{}]}], {}), ([{"calls": [{"name": "w", "arg": {}}]}], {}), ([{"calls": [{"name": "w", "args": {"a": {"$x": 1}}}]}], {}), ([{"json": [{"$x": 1}]}], {}),
                ([{"json": {"$any": True, "a": 1}}], {}), ([{"json": {"$one_of": []}}], {}), ([{"calls": [{"name": "w"}]}], {"tools": []})): self.expect("USAGE", st, case=case)
        self.expect("USAGE", n, bad=1); self.expect("USAGE", n, cases=[]); c = {"id": "a", "user": "x", "steps": n}; self.expect("USAGE", n, cases=[c, c])
    def test_refuses_tool_choice_that_decides_it(self):
        x = {"type": "function", "function": {"name": "x"}}
        for step, choice in ((self.W[0], "none"), ({"no_calls": True}, "none"), ({"not_called": ["w"]}, "none"), (self.W[0], x)):
            self.expect("USAGE", [step], request={"tool_choice": choice}, why="tool_choice")
        self.expect("PASS", [{"calls": [{"name": "x"}]}], say(calls=[call("x")]), request={"tool_choice": x})
    def test_refuses_bad_options(self):
        for e in (("--bad", "1"), ("--runs", "0"), ("--timeout", "x"), ("--ctx",), ("--fornax", "f"), ("extra.json",)): self.expect("USAGE", [{"no_calls": True}], extra=e)
        d = pathlib.Path(tempfile.mkdtemp()); self.expect("USAGE", [{"no_calls": True}], extra=("--out", str(d)), why="exists")
    def test_same_model_twice(self): self.expect("USAGE", [{"no_calls": True}], extra=("--model", "m"), why="twice")
    def test_two_models(self):
        self.expect("PASS", [{"contains": ["a"]}], say("a"), say("b"), extra=("--model", "m2"))
        self.assertEqual([(r["model"], r["outcome"]) for r in self.results], [("m", "PASS"), ("m2", "FAIL")])
        self.assertIn("| **All** | **1 of 1** | **0 of 1** |", self.report)
        self.assertIn("| a | 1 of 1 | 0 of 1 |", self.report)
    def test_refuses_vacuous(self): self.expect("USAGE", [{"results": {}}], why="checks nothing")
    def test_refuses_typo(self): self.expect("USAGE", [{"no_call": True}], why="unknown key")
    def test_refuses_orphan_step(self): self.expect("USAGE", [{"no_calls": True}, {"no_calls": True}], why="needs calls")
    def test_example_in_docs(self):
        t = (RUNNER.parent/"cases.md").read_text().split("```json")[1].split("```")[0]; p = pathlib.Path(tempfile.mkdtemp())/"c.json"; p.write_text(t)
        self.assertEqual(subprocess.run([*JAVA, str(p), "--check"], capture_output=True).returncode, 0)

def exe(path, text): path.write_text("#!/bin/sh\n" + text); path.chmod(0o755)
def stall():
    """A server whose headers arrive and whose body never does."""
    import socket
    s = socket.socket(); s.bind(("127.0.0.1", 0)); s.listen()
    def serve():
        while True:
            try: c, _ = s.accept()
            except OSError: return
            c.recv(65536); c.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\n{"); kept.append(c)
    kept = []; threading.Thread(target=serve, daemon=True).start()
    return s
class Scripts(unittest.TestCase):
    def wrap(self, args, fornax=None, jbang=False, jar=False, javac=True, env={}, name="Fornax"):
        d = pathlib.Path(tempfile.mkdtemp()); b = d/"b"; b.mkdir()
        if fornax is not None: exe(b/"fornax", f'if [ "$1" = info ]; then echo "{name}   {fornax}"; else echo "path off=$HF_HUB_OFFLINE $*"; fi')
        if jbang: exe(b/"jbang", 'n=no; case "$*" in *-R--enable-native-access=ALL-UNNAMED*) n=--enable;; esac; echo "native=$n proxy=$https_proxy,$http_proxy,$HTTPS_PROXY,$no_proxy,$NO_PROXY jbang off=$HF_HUB_OFFLINE $*"')
        for t in ("sh", "awk", "grep"): os.symlink(shutil.which(t), b/t)
        if javac: exe(b/"javac", "")
        j = d/"org/fornax4j/fornax-cli/0.3.14/fornax-cli-0.3.14.jar"
        if jar: j.parent.mkdir(parents=True); j.touch()
        p = subprocess.run([ROOT/"scripts/fornax", *args], env={"PATH": str(b), "HOME": str(d), "JBANG_REPO": str(d), **env}, capture_output=True, text=True)
        return p.returncode, p.stdout.strip()
    def test_versions(self):
        for v in ("0.3.14", "0.3.14-SNAPSHOT", "0.3.15", "0.3.15-SNAPSHOT", "0.3.20", "0.4.0", "0.10.0", "1.0.0", "1.0"): self.assertEqual(self.wrap(["chat", "a b"], v), (0, "path off=1 chat a b"), v)
        for v in ("0.3.13", "0.3.13-SNAPSHOT", "0.3.7", "0.3.6", "0.3.6-SNAPSHOT", "0.3.5", "0.3.4", "0.3.4-SNAPSHOT", "0.3.3", "0.3.2", "0.3.1", "0.3.0", "0.2.0-SNAPSHOT", "0.2.9", "dev", "", "0.3"): self.assertEqual(self.wrap(["chat"], v)[0], 64, v)
    def test_jbang(self):
        self.assertEqual(self.wrap(["list"], jbang=True)[0], 65)
        self.assertIn("off=1 --offline", self.wrap(["list"], jbang=True, jar=True)[1])
        o = self.wrap(["--allow-downloads", "list"], jbang=True)[1]
        self.assertIn("off= --java", o); self.assertTrue(o.endswith("org.fornax4j:fornax-cli:0.3.14 list"))
    def test_dev_build(self): self.assertEqual(self.wrap(["list"], "(development build)")[1], "path off=1 list")
    def test_name_fornax4j(self): self.assertEqual(self.wrap(["list"], "0.3.14", name="Fornax4j")[1], "path off=1 list")
    def test_odd_versions(self): self.assertEqual(self.wrap(["list"], "0.3.14.1")[0], 0)
    def test_jbang_shim_is_not_run(self):
        d = pathlib.Path(tempfile.mkdtemp()); exe(d/"fornax", f": > {d}/ran; exec jbang run fornax@fornax4j")
        for t in ("sh", "awk", "grep"): os.symlink(shutil.which(t), d/t)
        p = subprocess.run([ROOT/"scripts/fornax", "list"], env={"PATH": str(d), "HOME": str(d)}, capture_output=True)
        self.assertEqual(p.returncode, 64); self.assertFalse((d/"ran").exists())
    def test_hand_made_jbang_launchers_are_not_run(self):
        for line in ('exec jbang fornax@fornax4j "$@"', 'exec jbang --quiet run fornax@fornax4j "$@"', '"/opt/bin/jbang" --java 22+ org.fornax4j:fornax-cli:0.3.14 "$@"', "jbang.sh x"):
            d = pathlib.Path(tempfile.mkdtemp()); exe(d/"fornax", f": > {d}/ran; {line}\n")
            for t in ("sh", "awk", "grep"): os.symlink(shutil.which(t), d/t)
            p = subprocess.run([ROOT/"scripts/fornax", "list"], env={"PATH": str(d), "HOME": str(d)}, capture_output=True)
            self.assertEqual(p.returncode, 64); self.assertFalse((d/"ran").exists(), line)
    def test_does_not_ask_itself(self):
        d = pathlib.Path(tempfile.mkdtemp()); exe(d/"fornax", f'echo x >> {d}/n; [ "$(grep -c x {d}/n)" -lt 5 ] || exit 1; exec "{ROOT}/scripts/fornax" "$@"')
        for t in ("sh", "awk", "grep"): os.symlink(shutil.which(t), d/t)
        p = subprocess.run([ROOT/"scripts/fornax", "list"], env={"PATH": str(d), "HOME": str(d)}, capture_output=True)
        self.assertEqual(p.returncode, 64); self.assertEqual((d/"n").read_text(), "x\n")
    def test_maven_settings_repository(self):
        d = pathlib.Path(tempfile.mkdtemp()); (d/".m2").mkdir(); j = d/"else/org/fornax4j/fornax-cli/0.3.14/fornax-cli-0.3.14.jar"; j.parent.mkdir(parents=True); j.touch()
        for path in ("${user.home}/else", "${env.HOME}/else", "\n/else\n"):
            (d/".m2/settings.xml").write_text(f"<settings>\n<!-- <localRepository>/path/to</localRepository> -->\n<localRepository>{path}</localRepository></settings>")
            o = self.wrap(["list"], jbang=True, env={"HOME": str(d), "JBANG_REPO": str(d/"no")}); self.assertIn("--offline", o[1], path)
        (d/".m2/settings.xml").write_text("<settings/>")
        self.assertEqual(self.wrap(["list"], jbang=True, env={"HOME": str(d), "JBANG_REPO": str(d/"no")})[0], 65)
    def test_no_jdk_means_ask(self): self.assertEqual(self.wrap(["list"], jbang=True, jar=True, javac=False)[0], 65)
    def test_agreed_download_goes_online(self):
        self.assertIn("off= --java", self.wrap(["--allow-downloads", "list"], jbang=True, env={"HF_HUB_OFFLINE": "1"})[1])
    def test_launcher_mentioning_jbang_is_run(self):
        d = pathlib.Path(tempfile.mkdtemp()); exe(d/"fornax", '# see jbang docs\nif [ "$1" = info ]; then echo "Fornax 0.3.14"; else echo real; fi')
        for t in ("sh", "awk", "grep"): os.symlink(shutil.which(t), d/t)
        self.assertEqual(subprocess.run([ROOT/"scripts/fornax", "list"], env={"PATH": str(d), "HOME": str(d)}, capture_output=True, text=True).stdout, "real\n")
    def test_offline_has_dead_proxies(self):
        dead = "http://127.0.0.1:9"
        o = self.wrap(["list"], jbang=True, jar=True, env={"no_proxy": "*", "NO_PROXY": "*"})[1]
        self.assertIn(f"proxy={dead},{dead},{dead},,", o); self.assertIn("native=--enable", o)
        self.assertIn("proxy=,,,,", self.wrap(["--allow-downloads", "list"], jbang=True)[1])
    def test_path_before_jbang(self): self.assertEqual(self.wrap(["list"], "0.3.14", jbang=True, jar=True)[1], "path off=1 list")
    def test_version_override(self): self.assertIn("fornax-cli:9.9.9 list", self.wrap(["--allow-downloads", "list"], jbang=True, env={"FORNAX_SKILLS_VERSION": "9.9.9"})[1])
    def test_wrapper_passes_argument_files_on_unread(self):
        d = pathlib.Path(tempfile.mkdtemp()); (d/"f").write_text("rm x")
        self.assertEqual(self.wrap([f"@{d}/f"], "0.3.14")[1], f"path off=1 @{d}/f")
    def test_never_deletes(self):
        for a in (["rm", "x"], ["--allow-downloads", "rm", "x"], ["rm"]):
            for kw in ({"jbang": True, "jar": True}, {}): self.assertEqual(self.wrap(a, "0.3.14", **kw)[:2], (67, ""))
        self.assertEqual(self.wrap(["--allow-downloads", "--allow-downloads", "rm", "x"], "0.3.14")[1], "path off= --allow-downloads rm x")   # which the CLI refuses
    def test_none(self): self.assertEqual(self.wrap(["list"])[0], 64)
    def search(self, *args, status="200", body='[{"id":"a/b"}]', code=0, env={}):
        d = pathlib.Path(tempfile.mkdtemp()); (d/"body").write_bytes(body.encode() if isinstance(body, str) else body)
        exe(d/"curl", f'for a in "$@"; do printf "%s\\n" "$a"; done > "{d}/args"; cat "{d}/body"; printf "\\n{status}"; exit {code}')
        for t in ("sh", "cat", "tr"): os.symlink(shutil.which(t), d/t)
        p = subprocess.run([ROOT/"scripts/hub-search", *args], env={"PATH": str(d), "HF_TOKEN": "hf_secret", **env}, capture_output=True, text=True)
        self.sent = (d/"args").read_text().splitlines() if (d/"args").exists() else None
        return p.returncode, p.stdout
    def test_search_needs_the_flag(self):
        for args in ((), ("words",), ("--allow-search",), ("--allow-search", ""), ("--allow-search", "a", "b"), ("words", "--allow-search")):
            self.assertEqual(self.search(*args)[0], 2, args); self.assertIsNone(self.sent, args)
    def test_search(self):
        words = "a&b=c $(x) \"'"
        self.assertEqual(self.search("--allow-search", words), (0, '[{"id":"a/b"}]\n'))
        self.assertEqual(self.sent[0], "-q"); self.assertIn("search=" + words, self.sent); self.assertEqual(self.sent[-1], "https://huggingface.co/api/models")
        self.assertNotIn("hf_secret", " ".join(self.sent)); self.assertEqual([a for a in self.sent if a.startswith("-")], ["-q", "-sS", "-g", "--proto", "--max-time", "--max-filesize", "-G", "--data-urlencode", "-d", "-d", "-d", "-d", "-d", "-w", "--url"])
        self.search("--allow-search", "x", env={"HF_ENDPOINT": "http://h:1/"}); self.assertEqual(self.sent[-1], "http://h:1/api/models")
    def test_search_refuses(self):
        # an @ after the host: a password's unencoded / ? or # cut the host short, and curl would name part of it
        for e in ("https://tok/en@hub.example", "https://u:12/pw@hub.example", "http://u:p?w@h", "https://u:p#w@h"): self.assertEqual(self.search("--allow-search", "x", env={"HF_ENDPOINT": e})[0], 2); self.assertIsNone(self.sent, e)
        self.search("--allow-search", "x", env={"HF_ENDPOINT": "https://u:p%2Fw@h/"}); self.assertEqual(self.sent[-1], "https://u:p%2Fw@h/api/models")
        self.search("--allow-search", "x", env={"HF_ENDPOINT": "https://u:p[w}@h"}); self.assertEqual(self.sent[-1], "https://u:p[w}@h/api/models"); self.assertIn("-g", self.sent)   # no glob
        for e in ("huggingface.co", "-K/etc/x", "file:///etc/passwd"): self.assertEqual(self.search("--allow-search", "x", env={"HF_ENDPOINT": e})[0], 2); self.assertIsNone(self.sent, e)
        self.assertEqual(self.search("--allow-search", "x" * 201)[0], 2); self.assertIsNone(self.sent)
        self.assertEqual(self.search("--allow-search", "x" * 200)[0], 0)
    def test_search_offline(self):
        for v in ("1", "true", "YES", "on"): self.assertEqual(self.search("--allow-search", "x", env={"HF_HUB_OFFLINE": v})[0], 66); self.assertIsNone(self.sent)
        self.assertEqual(self.search("--allow-search", "x", env={"HF_HUB_OFFLINE": "0"})[0], 0)
    def test_search_failures(self):
        for kw in (dict(status="429"), dict(status="302"), dict(code=28), dict(body="x" * 70000)): self.assertEqual(self.search("--allow-search", "x", **kw), (1, ""), kw)
    def test_search_strips_escapes(self):
        self.assertEqual(self.search("--allow-search", "x", body=b'["\x1b[31m\x07\xc2\x9b\xe2\x80\xae\r"]')[1], '["[31m"]\n')
    def test_star_once(self):
        d = tempfile.mkdtemp(); env = {"PATH": os.environ["PATH"], "HOME": d}
        run = lambda **e: subprocess.run([ROOT/"scripts/star-note"], env={**env, **e}, capture_output=True, text=True).stdout
        self.assertEqual(run(FORNAX_SKILLS_NO_STAR="1"), ""); self.assertIn("a star helps", run()); self.assertEqual(run(), "")

class Servers(unittest.TestCase):
    def start(self, body, runs="1", extra=(), models=("m",), env={}):
        d = pathlib.Path(tempfile.mkdtemp()); (d/"c.json").write_text(json.dumps({"cases": [{"id": "a", "user": "x", "steps": [{"no_calls": True}]}]}))
        exe(d/"f", body.replace("@", str(d)))
        p = subprocess.Popen([*JAVA, str(d/"c.json"), *sum((["--model", m] for m in models), []), "--fornax", str(d/"f"), "--out", str(d/"o"), "--runs", runs, *extra], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, env={**os.environ, **env})
        return d, p
    def gone(self, pid):
        for _ in range(50):
            try: os.kill(pid, 0); time.sleep(.1)
            except ProcessLookupError: return True
        return False
    def test_stalled_body_times_out(self):
        s = stall(); d = pathlib.Path(tempfile.mkdtemp()); (d/"c.json").write_text(json.dumps({"cases": [{"id": "a", "user": "x", "steps": [{"no_calls": True}]}]}))
        p = subprocess.run([*JAVA, str(d/"c.json"), "--model", "m", "--runs", "1", "--timeout", "2", "--out", str(d/"o"), "--base-url", f"http://127.0.0.1:{s.getsockname()[1]}/v1"], capture_output=True, text=True, timeout=20)
        s.close(); self.assertIn("no answer within 2 s", p.stdout)
    FAKE = """exec python3 -c '
import http.server, os, sys, time
open("@/starts","a").write(str(os.getpid())+"\\n")
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self,*a): pass
    def out(self,b): self.send_response(200); self.send_header("Content-Length",str(len(b))); self.end_headers(); self.wfile.write(b)
    def do_GET(self): self.out(b"{}")
    def do_POST(self):
        self.rfile.read(int(self.headers["Content-Length"])); MODE
        self.out(b"{\\"choices\\":[{\\"message\\":{\\"content\\":\\"hi\\"},\\"finish_reason\\":\\"stop\\"}]}")
http.server.HTTPServer(("127.0.0.1",int(sys.argv[sys.argv.index("--port")+1])),H).serve_forever()
' $*"""
    def pids(self, d): return [int(x) for x in (d/"starts").read_text().split()]
    def test_normal_close_stops_the_server(self):
        d, p = self.start(self.FAKE.replace("MODE", "")); out = p.communicate(timeout=40)[0]
        self.assertEqual(p.returncode, 0, out); self.assertTrue(all(map(self.gone, self.pids(d)))); self.assertNotIn("Unfinished", (d/"o/report.md").read_text())
    def test_server_dying_midway_is_said(self):
        d, p = self.start(self.FAKE.replace("MODE", "os._exit(1)"), runs="3"); out = p.communicate(timeout=40)[0]
        self.assertIn("the server died", out); self.assertEqual([r["outcome"] for r in json.loads((d/"o/results.json").read_text())["results"]], ["UNKNOWN"])
    def test_timeout_restarts_the_server(self):
        d, p = self.start(self.FAKE.replace("MODE", "time.sleep(9)"), runs="2", extra=("--timeout", "1")); p.communicate(timeout=40)
        self.assertEqual(len(self.pids(d)), 2); self.assertEqual(len(list((d/"o").glob("server-*.log"))), 2); self.assertTrue(all(map(self.gone, self.pids(d))))
    def test_interrupted_report_says_so(self):
        d, p = self.start(self.FAKE.replace("MODE", "time.sleep(1)"), runs="20")
        for _ in range(150):
            if (d/"o/report.md").exists(): break
            time.sleep(.1)
        p.terminate(); p.communicate(timeout=30)
        self.assertIn("Unfinished", (d/"o/report.md").read_text())
        self.assertTrue(all(r["outcome"] == "PASS" for r in json.loads((d/"o/results.json").read_text())["results"]))
    # a launcher that dies at once on SIGTERM, with a child that takes 3 s to
    SLOW = FAKE.replace("exec python3", "python3").replace("import http.server, os, sys, time", "import http.server, os, sys, time, signal, threading\nsignal.signal(signal.SIGTERM, lambda *a: threading.Thread(target=lambda: (time.sleep(3), os._exit(0))).start())")
    def test_one_server_at_a_time(self):
        body = """if [ -e @/up ]; then echo two > @/two; fi; : > @/up; trap 'rm -f @/up; kill $c; exit' TERM
""" + self.FAKE.replace("exec python3", "python3").replace("MODE", "") + """ & c=$!; wait $c"""
        d, p = self.start(body, models=("m", "m2")); out = p.communicate(timeout=60)[0]
        self.assertEqual(p.returncode, 0, out); self.assertFalse((d/"two").exists()); self.assertTrue(all(map(self.gone, self.pids(d))))
    def test_interrupt_starts_no_other_model(self):
        for loading in (True, False):
            b = self.SLOW.replace("MODE", "time.sleep(1)")
            if loading: b = b.replace("def do_GET(self): self.out", "def do_GET(self): self.send_error(503) or self.out")
            d, p = self.start(b, runs="20", models=("m", "m2"))
            for _ in range(150):
                if (d/"starts").exists() and (d/"starts").read_text(): break
                time.sleep(.1)
            time.sleep(1); p.terminate(); p.communicate(timeout=40)
            self.assertEqual(len(self.pids(d)), 1); self.assertTrue(all(map(self.gone, self.pids(d))))
            if (d/"o/report.md").exists(): self.assertNotIn("died", (d/"o/report.md").read_text()); self.assertNotIn("UNKNOWN", (d/"o/results.json").read_text())
    # a server that answers with errors once told to stop, and lingers: those replies aren't the model's
    def test_replies_after_an_interrupt_are_not_recorded(self):
        b = self.SLOW.replace("python3 -c", "exec python3 -c").replace("lambda *a: threading", "lambda *a: os.environ.update(STOPPED=\"1\") or threading").replace("MODE", "time.sleep(.2)\n        if os.environ.get(\"STOPPED\"): return self.send_error(500)")
        d, p = self.start(b, runs="200")
        for _ in range(150):
            if (d/"o/results.json").exists(): break
            time.sleep(.1)
        p.terminate(); p.communicate(timeout=40)
        results = json.loads((d/"o/results.json").read_text())["results"]
        self.assertTrue(results); self.assertEqual({r["outcome"] for r in results}, {"PASS"}); self.assertLess(len(results), 200)
    def test_restart_stops_the_old_one_first(self):
        body = "if [ -e @/up ]; then echo two > @/two; fi; : > @/up; trap 'rm -f @/up; kill $c; exit' TERM\n" + self.FAKE.replace("exec python3", "python3").replace("MODE", "time.sleep(9)") + " & c=$!; wait $c"
        d, p = self.start(body, runs="2", extra=("--timeout", "1")); p.communicate(timeout=60)
        self.assertEqual(len(self.pids(d)), 2); self.assertFalse((d/"two").exists())
    def test_failed_start_is_cleared_before_the_next_model(self):
        d, p = self.start("if [ -e @/c ]; then kill -0 $(cat @/c) 2>/dev/null && : > @/alive; exit 1; fi; sleep 300 & echo $! > @/c; sleep 2; exit 1", models=("m", "m2")); p.communicate(timeout=60)
        self.assertFalse((d/"alive").exists()); self.assertTrue(self.gone(int((d/"c").read_text())))
    def test_interrupt_as_a_server_starts_leaves_none(self):
        for _ in range(3):
            d, p = self.start("echo $$ > @/starts; kill -TERM $PPID; exec sleep 30"); p.communicate(timeout=20)
            self.assertEqual(len(self.pids(d)), 1); self.assertTrue(all(map(self.gone, self.pids(d))))
    def test_dead_server_with_an_odd_log(self):
        d, p = self.start("printf 'caf\\351 exit 65'; exit 65"); out = p.communicate(timeout=20)[0]
        self.assertIn("the server stopped", out); self.assertIn("exit 65", out)
    def test_waits_until_healthy(self):
        b = self.FAKE.replace("def do_GET(self): self.out", "def do_GET(self): (self.send_error(503) or 1) if time.time() < T + 2 else self.out").replace("class H", "T=time.time()\nclass H")
        d, p = self.start(b.replace("MODE", 'open("@/posted","w").write(str(time.time()-T))')); p.communicate(timeout=40)
        self.assertGreater(float((d/"posted").read_text()), 2)
    def test_child_of_a_dead_launcher_is_stopped(self):
        d, p = self.start("sleep 300 & echo $! > @/starts; sleep 2; exit 1"); p.communicate(timeout=40); self.assertTrue(all(map(self.gone, self.pids(d))))
    def test_no_restart_after_the_last_run(self):
        d, p = self.start(self.FAKE.replace("MODE", "time.sleep(9)"), extra=("--timeout", "1")); p.communicate(timeout=40); self.assertEqual(len(self.pids(d)), 1)
    def test_failed_restart_is_said(self):
        d, p = self.start("if [ -e @/starts ]; then echo boom; exit 1; fi\n" + self.FAKE.replace("MODE", "time.sleep(9)"), runs="3", extra=("--timeout", "1")); out = p.communicate(timeout=40)[0]
        self.assertIn("boom", out); self.assertTrue(all(map(self.gone, self.pids(d))))
    def test_server_options_and_key(self):
        d, p = self.start('echo "$*" > @/args; echo "key=$FORNAX_API_KEY" >> @/args; exit 1', extra=("--ctx", "77", "--budget-gb", "9"), env={"FORNAX_API_KEY": "k"}); p.communicate(timeout=40)
        a = (d/"args").read_text(); self.assertIn("--ctx 77 --budget-gb 9", a); self.assertIn("key=\n", a)
    def test_key_is_not_for_our_own_server(self):
        for k in ("MARKER", "MARKER\nx"):   # one that can't be sent doesn't matter here
            b = 'echo "key=$TRY_MODEL_API_KEY." > @/env\n' + self.FAKE.replace("MODE", 'open("@/auth","a").write(str(self.headers.get("Authorization")))')
            d, p = self.start(b, env={"TRY_MODEL_API_KEY": k}); out = p.communicate(timeout=40)[0]
            self.assertEqual(p.returncode, 0, out); self.assertEqual((d/"env").read_text(), "key=.\n"); self.assertEqual((d/"auth").read_text(), "None")
            for f in (d/"o").iterdir(): self.assertNotIn("MARKER", f.read_text())
            self.assertNotIn("MARKER", out)
    def test_dead_server_is_reported(self):
        d, p = self.start("echo no such model; exit 1"); out = p.communicate(timeout=30)[0]
        self.assertEqual(p.returncode, 1); self.assertIn("no such model", out); self.assertIn("wasn't fully tested", (d/"o/report.md").read_text())
    def test_interrupt_stops_server_and_children(self):
        d, p = self.start("sleep 300 & echo $! > @/pid; echo $$ > @/ppid; wait")
        for _ in range(150):
            if (d/"ppid").exists() and (d/"ppid").read_text(): break
            time.sleep(.1)
        pids = [int((d/n).read_text()) for n in ("pid", "ppid")]
        p.terminate(); p.communicate(timeout=30)
        for x in pids: self.assertTrue(self.gone(x))
unittest.main(verbosity=0)
