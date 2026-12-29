"""Tests for assets/setup/bin/droid-engine. Run: python3 -I app/src/test/python/test_droid_engine.py (also run by AdapterTest)."""
import sys
sys.dont_write_bytecode = True  # the script lives in the app assets: no __pycache__ there
import importlib.machinery
import importlib.util
import json
import os
import stat
import subprocess
import sys
import tempfile
import textwrap
import time
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
ADAPTER = os.path.join(HERE, '../../main/assets/setup/bin/droid-engine')
SAMPLES = os.path.join(HERE, '../resources/engines')
loader = importlib.machinery.SourceFileLoader('droid_engine', ADAPTER)
de = importlib.util.module_from_spec(importlib.util.spec_from_loader('droid_engine', loader))
loader.exec_module(de)


def convert(engine, name, code=0):
    tr = de.ENGINES[engine](None)
    out = tr.start()
    with open(os.path.join(SAMPLES, name)) as f:
        for line in f:
            out += tr.feed(json.loads(line))
    return out + [tr.end(code, '')]


class Describe(unittest.TestCase):
    def test_wrapped(self):
        self.assertEqual(de.describe_command("/bin/bash -lc ls"), 'ls')
        self.assertEqual(de.describe_command("/bin/bash -lc 'shot'"), 'Looking at the screen')
        self.assertEqual(de.describe_command("/bin/bash -lc \"android 'input -d 4 tap 540 222'\""), 'Tapping the screen')
        self.assertEqual(de.describe_command("android 'am start --display 4 -n x/y'"), 'Opening an app')
        self.assertEqual(de.describe_command('android input -d 4 swipe 1 2 3 4'), 'Swiping')
        self.assertEqual(len(de.describe_command('echo ' + 'x' * 200)), 60)


class Codex(unittest.TestCase):
    def test_new(self):
        out = convert('codex', 'codex-new.jsonl')
        self.assertEqual(out[0], {'type': 'system', 'subtype': 'init', 'session_id': '01a1ddd8-1dbf-7762-afe9-090ed9db7961'})
        steps = [o for o in out if o['type'] == 'assistant' and o['message']['content'][0]['type'] == 'tool_use']
        self.assertEqual(len(steps), 1)  # started and completed are one step
        self.assertEqual(steps[0]['message']['content'][0]['input']['description'], 'ls')
        self.assertFalse(out[-1]['is_error'])
        self.assertIn('PINEAPPLE-7319', out[-1]['result'])

    def test_resume_announces_session_up_front(self):
        tr = de.Codex('abc')
        self.assertEqual(tr.start()[0]['session_id'], 'abc')
        self.assertEqual(tr.feed({'type': 'thread.started', 'thread_id': 'abc'}), [])

    def test_failure(self):
        out = convert('codex', 'codex-error.jsonl', code=1)
        self.assertTrue(out[-1]['is_error'])
        self.assertIn('not supported', out[-1]['result'])

    def test_warning_item_is_not_a_failure(self):
        out = convert('codex', 'codex-error.jsonl')  # first item is a type=error warning; turn.failed decides
        self.assertTrue(out[-1]['is_error'])
        out = convert('codex', 'codex-new.jsonl')
        self.assertFalse(out[-1]['is_error'])

    def test_command(self):
        c = de.Codex.command(None, 'm1')
        self.assertEqual(c[:2], ['codex', 'exec'])
        self.assertNotIn('resume', c)
        self.assertIn('--dangerously-bypass-approvals-and-sandbox', c)
        self.assertEqual(c[-1], '-')
        r = de.Codex.command('sid', '')
        self.assertEqual(r[2:4], ['resume', '--json'])
        self.assertEqual(r[-2:], ['sid', '-'])
        self.assertNotIn('-m', r)


class OpenCode(unittest.TestCase):
    def test_new(self):
        out = convert('opencode', 'opencode-new.jsonl')
        self.assertEqual(out[0]['session_id'], 'ses_e22272822ffepBB7CC0N4KibaD')
        steps = [o['message']['content'][0]['input']['description'] for o in out
                 if o['type'] == 'assistant' and o['message']['content'][0]['type'] == 'tool_use']
        self.assertEqual(steps, ['ls', 'Looking at the screen'])  # reading a PNG is looking at the screen
        self.assertEqual(out[-1]['result'], 'Code text: `CODE PINEAPPLE-7319`. Rectangle color: red.')

    def test_error_prefers_specific_message(self):
        out = convert('opencode', 'opencode-error.jsonl')
        self.assertTrue(out[-1]['is_error'])
        self.assertEqual(out[-1]['result'], 'Model not found: opencode/nonexistent-model.')

    def test_no_answer_is_an_error(self):
        tr = de.OpenCode(None)
        r = tr.end(1, 'boom\nSession not found')
        self.assertTrue(r['is_error'])
        self.assertEqual(r['result'], 'Session not found')

    def test_a_stuck_turn_reports_the_error_opencode_logged(self):
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, 'opencode.log'), 'w') as f:
                f.write('timestamp=2026-11-20T23:36:14.905Z level=INFO run=1 message=init\n'
                        'timestamp=2026-11-20T23:30:00.000Z level=ERROR run=1 message="stream error" error.error="AI_APICallError: old"\n'
                        'timestamp=2026-11-20T23:36:15.490Z level=ERROR run=1 message="stream error" providerID=opencode '
                        'error.error="AI_APICallError: Free usage limit reached. Subscribe to keep going."\n')
            saved, de.OPENCODE_LOG = de.OPENCODE_LOG, d
            try:
                since = de.datetime.fromisoformat('2026-11-20T23:36:00+00:00').timestamp()
                self.assertEqual(de.opencode_log_error(since), 'Free usage limit reached. Subscribe to keep going.')
                self.assertIsNone(de.opencode_log_error(since + 3600))  # nothing since then
            finally:
                de.OPENCODE_LOG = saved

    def test_newer_opencodes_log_the_error_as_a_cause(self):
        with tempfile.TemporaryDirectory() as d:
            with open(os.path.join(d, 'opencode.log'), 'w') as f:
                f.write('timestamp=2026-12-26T17:33:04.623Z level=ERROR run=051f6835 message="Failed to drain Session" '
                        'cause="AI.Error: Free usage limit reached. Subscribe to keep going.\\n    at uxH (/$bunfs/root/c.js:6:7069)"\n')
            saved, de.OPENCODE_LOG = de.OPENCODE_LOG, d
            try:
                self.assertEqual(de.opencode_log_error(0), 'Free usage limit reached. Subscribe to keep going.')
            finally:
                de.OPENCODE_LOG = saved

    def test_an_error_event_with_only_a_message(self):
        tr = de.OpenCode(None)
        tr.start()
        tr.feed({'type': 'error', 'error': {'type': 'provider.free-limit', 'message': 'Free usage limit reached.', 'status': 429}})
        r = tr.end(1, '')
        self.assertTrue(r['is_error'])
        self.assertEqual(r['result'], 'Free usage limit reached.')

    def test_default_model_is_a_free_one_that_sees_images(self):
        def model(provider, name, image, cost=0, tools=True):
            return provider + '/' + name + '\n' + json.dumps({
                'id': name, 'providerID': provider, 'status': 'active', 'cost': {'input': cost, 'output': cost},
                'capabilities': {'toolcall': tools, 'input': {'text': True, 'image': image}}}, indent=2) + '\n'
        listing = (model('opencode', 'beam-free', False) + model('anthropic', 'claude-x', True, cost=3)
                   + model('opencode', 'vl-free', True, tools=False) + model('opencode', 'super-vl-free', True))
        self.assertEqual(de.pick_opencode_model(listing), 'opencode/super-vl-free')
        self.assertIsNone(de.pick_opencode_model(model('opencode', 'beam-free', False)))
        self.assertIsNone(de.pick_opencode_model('Error: no network'))

    def test_a_provider_key_leaves_the_default_to_opencode(self):
        with tempfile.TemporaryDirectory() as d, \
                mock.patch.object(de, 'OPENCODE_AUTH', os.path.join(d, 'auth.json')), \
                mock.patch.object(de.subprocess, 'run', return_value=subprocess.CompletedProcess([], 0, stdout='')) as models:
            de.opencode_default()  # no auth.json: a free model is looked for
            with open(de.OPENCODE_AUTH, 'w') as f:
                f.write('{}')
            de.opencode_default()  # no keys in it either
            self.assertEqual(models.call_count, 2)
            with open(de.OPENCODE_AUTH, 'w') as f:
                json.dump({'anthropic': {'type': 'api', 'key': 'k'}}, f)
            self.assertIsNone(de.opencode_default())
            self.assertEqual(models.call_count, 2)  # not asked

    def test_command(self):
        c = de.OpenCode.command('ses_x', 'anthropic/claude-sonnet-4-5')
        self.assertNotIn('--', c)  # the prompt goes on stdin
        self.assertTrue(de.OpenCode.prompt_on_stdin)
        self.assertIn('--auto', c)
        self.assertEqual(c[c.index('--session') + 1], 'ses_x')


class Agy(unittest.TestCase):
    """Antigravity, played by a script that answers as `agy acp` 1.6.5 does: a prompt sent while another runs joins it,
    and the first is answered at once."""
    FAKE = '''\
        #!/usr/bin/env python3
        import json, sys, time
        def say(**o): print(json.dumps({"jsonrpc": "2.0", **o}), flush=True)
        def update(**u): say(method="session/update", params={"sessionId": "s", "update": u})
        def text(id, *pieces):
            for p in pieces: update(sessionUpdate="agent_message_chunk", messageId=id, content={"type": "text", "text": p})
        print("ERROR: logging before google.Init: I1229 08:49:54.452721 1 x.go:64] noise", file=sys.stderr, flush=True)
        MODELS = {"models": {"availableModels": [{"modelId": "neon"}]}}
        model, running = "default", None
        for line in sys.stdin:
            m = json.loads(line)
            id, method, p = m.get("id"), m.get("method"), m.get("params") or {}
            if method == "session/new" and "SIGNED_OUT" in OPTS: say(id=id, error={"code": -32000, "message": "Authentication required"})
            elif method == "session/new": say(id=id, result={"sessionId": "new-id", **({} if "OFFLINE" in OPTS else MODELS)})
            elif method == "session/resume" and p["sessionId"] == "broken": say(id=id, error={"code": -1, "message": "cannot open it"})
            elif method == "session/resume": say(id=id, result=MODELS)
            elif method == "session/set_model" and p["modelId"] == "gone": say(id=id, error={"code": -1, "message": "Unknown model ID: gone"})
            elif method == "session/set_model": model = p["modelId"]; say(id=id, result={})
            elif method == "session/prompt":
                t = p["prompt"][0]["text"]
                if running:
                    say(id=running, result={"stopReason": "end_turn"})
                    text("m2", "Both: " + t); say(id=id, result={"stopReason": "end_turn"}); running = None
                elif t == "long":
                    text("m1", "On ", "it."); update(sessionUpdate="tool_call", toolCallId="c", name="run_command", args={"CommandLine": "ls", "toolSummary": "Listing"})
                    running = id
                elif t == "die": print("panic: out of memory", file=sys.stderr, flush=True); sys.exit(2)
                elif t == "drop":
                    text("m1", "Looking."); text("m2", "\\n⚠ There was a network ", "issue.\\n"); say(id=id, result={"stopReason": "end_turn"})
                elif t == "blip":
                    text("m1", "\\n⚠ A hiccup.\\n"); text("m2", "Done."); say(id=id, result={"stopReason": "end_turn"})
                elif t == "quota": say(id=id, error={"code": -1, "message": "You've reached your quota limit."})
                elif t == "ask":
                    say(id=99, method="session/request_permission", params={"options": [{"optionId": "no", "kind": "reject_once"}, {"optionId": "yes", "kind": "allow_once"}]})
                    text("m1", "allowed: " + json.loads(sys.stdin.readline())["result"]["outcome"]["optionId"]); say(id=id, result={"stopReason": "end_turn"})
                else: text("m1", f"{model}: {t}"); say(id=id, result={"stopReason": "end_turn"})
            elif id: say(id=id, result={})
        '''

    def chat(self, *messages, args=(), opts='', usage=None):
        """What the engine puts out for [messages], each sent once what the one before it led to has begun."""
        with tempfile.TemporaryDirectory() as d:
            fake = os.path.join(d, 'agy')
            head, body = textwrap.dedent(self.FAKE).split('\n', 1)
            with open(fake, 'w') as f:
                f.write(f'{head}\nOPTS = {opts!r}\nimport sys\nif sys.argv[1] == "usage": print({json.dumps(usage)!r}); sys.exit()\n{body}')
            os.chmod(fake, 0o755)
            p = subprocess.Popen([sys.executable, '-I', ADAPTER, 'agy', *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                 env=dict(os.environ, PATH=d + os.pathsep + os.defpath))
            out = []
            for m in messages:
                p.stdin.write(json.dumps({'type': 'user', 'message': {'role': 'user', 'content': m}}) + '\n')
                p.stdin.flush()
                while True:
                    line = p.stdout.readline()
                    if not line:
                        break
                    out.append(json.loads(line))
                    if out[-1]['type'] == 'result' or 'tool_use' in line:
                        break
            p.stdin.close()
            out += [json.loads(l) for l in p.stdout]
            p.stdout.close()
            self.assertEqual(p.wait(timeout=10), 0)
            return out

    def texts(self, out):
        return [c.get('text') or c['input']['description'] for o in out if o['type'] == 'assistant' for c in o['message']['content']]

    def results(self, out):
        return [(o['is_error'], o['result']) for o in out if o['type'] == 'result']

    def test_recorded(self):
        out = convert('agy', 'agy-new.jsonl')
        self.assertEqual(out[0], {'type': 'system', 'subtype': 'init', 'session_id': '135fcc8f-43ec-4751-9e6c-be641b6ff2cf'})
        self.assertEqual(self.texts(out), ["I'll look.", 'Checking files', 'Looking at the screen', 'Found PINEAPPLE-7319.'])
        self.assertEqual(self.results(out), [(False, 'Found PINEAPPLE-7319.')])
        self.assertEqual(self.results(convert('agy', 'agy-error.jsonl')), [(True, 'authentication failed or timed out')])

    def test_one_process_for_every_turn(self):
        out = self.chat('one', 'two', args=['--resume', 'old-id', '--model', 'neon'])
        self.assertEqual([o['session_id'] for o in out if o.get('subtype') == 'init'], ['old-id'])
        self.assertEqual(self.results(out), [(False, 'neon: one'), (False, 'neon: two')])

    def test_a_message_joins_the_turn_it_comes_in(self):
        out = self.chat('long', 'and this')
        self.assertEqual(self.texts(out), ['On it.', 'Listing', 'Both: and this'])
        self.assertEqual(self.results(out), [(False, 'Both: and this')])

    def test_what_stops_it_from_starting_is_said_each_time(self):
        for args, opts, why in ((['--model', 'gone'], '', 'Unknown model ID: gone'), (['--resume', 'broken'], '', 'cannot open it'),
                                ([], 'SIGNED_OUT', 'Authentication required'), (['--model', 'neon'], 'OFFLINE', "Network error: can't reach Google")):
            self.assertEqual(self.results(self.chat('hi', args=args, opts=opts)), [(True, why)])

    def test_its_last_words_when_it_goes_mid_turn(self):
        self.assertEqual(self.results(self.chat('die')), [(True, 'panic: out of memory')])

    def test_a_failure_it_says_as_a_message_fails_the_turn_unless_it_gets_past_it(self):
        out = self.chat('drop', 'blip')
        self.assertEqual(self.texts(out), ['Looking.', 'Done.'])
        self.assertEqual(self.results(out), [(True, 'There was a network issue.'), (False, 'Done.')])

    def test_it_may_do_what_it_asks_to(self):
        self.assertEqual(self.results(self.chat('ask')), [(False, 'allowed: yes')])

    def test_a_used_up_limit_says_when_its_back(self):
        def usage(left):
            return {'command': {'data': {'groups': [
                {'buckets': [{'id': 'gemini-weekly', 'remaining_fraction': .6, 'reset_time': '2027-01-04T23:26:29Z'},
                             {'id': 'gemini-5h', 'remaining_fraction': left, 'reset_time': '2026-12-29T21:07:19Z'}]},
                {'buckets': [{'id': '3p-weekly', 'remaining_fraction': 0, 'reset_time': '2027-01-05T00:00:00Z'}]}]}}}
        self.assertEqual(self.results(self.chat('quota', usage=usage(0))), [(True, 'Gemini AI usage limit reached|1798578439')])
        self.assertEqual(self.results(self.chat('quota', usage=usage(.3))), [(True, "You've reached your quota limit.")])
        self.assertEqual(self.results(self.chat('quota', usage=usage(.3), args=['--model', 'claude-opus-5-5-high'])), [(True, 'Gemini AI usage limit reached|1799107200')])
        self.assertEqual(self.results(self.chat('quota')), [(True, "You've reached your quota limit.")])


class Messages(unittest.TestCase):
    def test_text(self):
        self.assertEqual(de.message_text('{"type":"user","message":{"role":"user","content":"hi"}}'), 'hi')
        self.assertEqual(de.message_text('{"type":"user","message":{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}}'), 'a\nb')
        self.assertIsNone(de.message_text('not json'))
        self.assertIsNone(de.message_text('{"type":"assistant"}'))


class EndToEnd(unittest.TestCase):
    """The real script against a fake `codex` that answers each prompt, to check queueing and exit behavior."""

    ANSWERS = '''\
        #!/bin/sh
        prompt=$(cat)
        sleep 1
        echo '{"type":"thread.started","thread_id":"sess-1"}'
        echo '{"type":"item.completed","item":{"id":"i","type":"agent_message","text":"answer to: '"$prompt"'"}}'
        echo '{"type":"turn.completed"}'
        '''

    def run_adapter(self, lines, delays, args=('codex',), fake_codex=ANSWERS):
        with tempfile.TemporaryDirectory() as d:
            fake = os.path.join(d, 'codex')
            open(fake, 'w').write(textwrap.dedent(fake_codex))
            os.chmod(fake, os.stat(fake).st_mode | stat.S_IXUSR)
            # only the system's own tools besides the fake: a fake that can't run must not fall through to a real agent
            env = dict(os.environ, PATH=d + os.pathsep + os.defpath)
            p = subprocess.Popen([sys.executable, '-I', ADAPTER, *args], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 text=True, env=env)
            for line, delay in zip(lines, delays):
                p.stdin.write(json.dumps({'type': 'user', 'message': {'role': 'user', 'content': line}}) + '\n')
                p.stdin.flush()
                time.sleep(delay)
            p.stdin.close()
            out = p.stdout.read()
            p.wait(timeout=30)
            return [json.loads(l) for l in out.splitlines()], p.returncode

    def test_one_turn(self):
        out, rc = self.run_adapter(['one'], [0])
        self.assertEqual(rc, 0)
        self.assertEqual(sum(o['type'] == 'result' for o in out), 1)
        self.assertEqual(out[-1]['result'], 'answer to: one')

    def test_message_during_a_turn_is_queued_and_each_turn_gets_its_result(self):
        out, rc = self.run_adapter(['first', 'second'], [0.3, 0])
        results = [o['result'] for o in out if o['type'] == 'result']
        self.assertEqual(results, ['answer to: first', 'answer to: second'])
        texts = [o['message']['content'][0]['text'] for o in out if o['type'] == 'assistant']
        self.assertEqual(texts, ['answer to: first', 'answer to: second'])

    def test_a_failure_reports_the_last_line_on_stderr(self):
        noisy = '''\
            #!/bin/sh
            cat >/dev/null
            noise=$(seq 1 5000 | sed 's/^/warning /')
            { echo "$noise"; echo 'the real reason'; } >&2
            exit 3
            '''
        out, rc = self.run_adapter(['one'], [0], fake_codex=noisy)
        self.assertEqual(out[-1]['result'], 'the real reason')
        self.assertTrue(out[-1]['is_error'])

    def test_a_codex_that_cannot_run_commands_stops_at_once(self):
        incomplete = '''\
            #!/bin/sh
            cat >/dev/null
            echo '{"type":"thread.started","thread_id":"t1"}'
            echo '{"type":"item.completed","item":{"id":"item_0","type":"error","message":"Code Mode is unavailable because failed to spawn code-mode host /root/.local/bin/codex-code-mode-host: host executable was not found."}}'
            exec sleep 60
            '''
        started = time.monotonic()
        out, rc = self.run_adapter(['one'], [0], fake_codex=incomplete)
        self.assertEqual([o['type'] for o in out], ['system', 'result'])
        self.assertEqual((out[-1]['is_error'], out[-1]['result']), (True, 'codex: incomplete'))
        self.assertLess(time.monotonic() - started, 20)

    def test_eof_without_messages_exits(self):
        out, rc = self.run_adapter([], [])
        self.assertEqual((out, rc), ([], 0))

    def test_missing_engine_binary_is_an_error_result(self):
        with tempfile.TemporaryDirectory() as d:
            env = dict(os.environ, PATH=d)  # no codex here
            p = subprocess.run([sys.executable, '-I', ADAPTER, 'codex'], input=json.dumps(
                {'type': 'user', 'message': {'content': 'x'}}) + '\n', capture_output=True, text=True, env=env)
            res = json.loads(p.stdout.splitlines()[-1])
            self.assertTrue(res['is_error'])
            self.assertIn('Could not start codex', res['result'])


if __name__ == '__main__':
    unittest.main()
