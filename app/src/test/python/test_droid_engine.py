"""Tests for assets/setup/bin/droid-engine. Run: python3 -I app/src/test/python/test_droid_engine.py (also run by AdapterTest)."""
import sys
sys.dont_write_bytecode = True  # the script lives in the app assets: no __pycache__ there
import importlib.machinery
import importlib.util
import json
import os
import re
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
ADAPTER = os.path.join(HERE, '../../main/assets/setup/bin/droid-engine')
SAMPLES = os.path.join(HERE, '../resources/engines')
loader = importlib.machinery.SourceFileLoader('droid_engine', ADAPTER)
de = importlib.util.module_from_spec(importlib.util.spec_from_loader('droid_engine', loader))
loader.exec_module(de)


def convert(engine, name, code=0, session=None):
    tr = de.ENGINES[engine](session)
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

    def test_command_with_provider_and_reasoning(self):
        c = de.Codex.command(None, 'm1', provider=['-c', 'model_provider="droid_custom"'], reasoning='high')
        self.assertEqual(c[:2], ['codex', 'exec'])
        self.assertEqual(c[-1], '-')
        self.assertIn('model_provider="droid_custom"', c)
        self.assertIn('model_reasoning_effort="high"', c)
        r = de.Codex.command('sid', '', reasoning='high')
        self.assertEqual(r[2:4], ['resume', '--json'])
        self.assertEqual(r[-2:], ['sid', '-'])
        self.assertIn('model_reasoning_effort="high"', r)
        # Only the levels Codex accepts are passed on.
        self.assertNotIn('model_reasoning_effort="extreme"', de.Codex.command(None, 'm1', reasoning='extreme'))
        for level in ('minimal', 'low', 'medium', 'high', 'xhigh'):
            self.assertIn('model_reasoning_effort="%s"' % level, de.Codex.command(None, '', reasoning=level))


class Provider(unittest.TestCase):
    """Setup's custom OpenAI-compatible provider files for Codex (codex_provider)."""

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        d = self.dir.name
        self.json = os.path.join(d, 'provider.json')
        self.key = os.path.join(d, 'provider.key')
        self.patches = [mock.patch.object(de, 'PROVIDER_JSON', self.json), mock.patch.object(de, 'PROVIDER_KEY', self.key)]
        for p in self.patches:
            p.start()

    def tearDown(self):
        for p in self.patches:
            p.stop()
        self.dir.cleanup()

    def write(self, conf, key=None):
        with open(self.json, 'w') as f:
            json.dump(conf, f)
        if key is not None:
            with open(self.key, 'w') as f:
                f.write(key)

    def test_missing(self):
        self.assertEqual(de.codex_provider(), (None, [], {}))
        self.assertIsNone(de.read_provider())

    def test_read_provider(self):
        with open(self.json, 'w') as f:
            f.write('{ not json')
        with self.assertRaises(ValueError):
            de.read_provider()
        self.write({'base_url': ' https://api.example.com/v1 ', 'model': ' llama-3 ', 'wire_api': 'responses'}, '  secret\n')
        self.assertEqual(de.read_provider(), ('https://api.example.com/v1', 'llama-3', 'responses', 'secret'))
        os.remove(self.key)
        self.write({'base_url': 'http://10.0.2.2:11434/v1'})
        self.assertEqual(de.read_provider(), ('http://10.0.2.2:11434/v1', None, 'responses', ''))
        self.write({'base_url': 'https://api.example.com/v1', 'model': 'm'})
        self.assertEqual(de.read_provider(), ('https://api.example.com/v1', 'm', 'responses', ''))

    def test_with_key(self):
        self.write({'base_url': 'https://api.example.com/v1', 'model': 'llama-3', 'wire_api': 'responses'}, '  secret\n')
        model, args, env = de.codex_provider()
        self.assertEqual(model, 'llama-3')
        self.assertEqual(env, {'DROID_PROVIDER_API_KEY': 'secret'})
        self.assertIn('model_provider="droid_custom"', args)
        self.assertIn('model_providers.droid_custom.name="Custom"', args)
        self.assertIn('model_providers.droid_custom.base_url="https://api.example.com/v1"', args)
        self.assertIn('model_providers.droid_custom.wire_api="responses"', args)
        self.assertIn('model_providers.droid_custom.env_key="DROID_PROVIDER_API_KEY"', args)

    def test_without_key(self):
        # No key file: no env_key (codex errors on one naming an unset variable) and no env var.
        self.write({'base_url': 'https://api.example.com/v1', 'model': 'llama-3'})
        model, args, env = de.codex_provider()
        self.assertEqual(model, 'llama-3')
        self.assertEqual(env, {})
        self.assertNotIn('model_providers.droid_custom.env_key="DROID_PROVIDER_API_KEY"', args)
        self.assertIn('model_providers.droid_custom.wire_api="responses"', args)  # the default

    def test_bad_settings(self):
        with open(self.json, 'w') as f:
            f.write('{ not json')
        with self.assertRaises(ValueError):
            de.codex_provider()
        self.write({'base_url': ' '})
        with self.assertRaises(ValueError):
            de.codex_provider()

    def test_optional_pi_limits(self):
        self.assertEqual(de.provider_limits(), (None, None))  # no file yet
        self.write({'base_url': 'https://api.example.com/v1', 'context_window': 8000, 'max_tokens': 2048})
        self.assertEqual(de.provider_limits(), (8000, 2048))
        # Bad values are ignored, not passed on as model limits.
        self.write({'base_url': 'https://api.example.com/v1', 'context_window': 'big', 'max_tokens': -1})
        self.assertEqual(de.provider_limits(), (None, None))
        self.write({'base_url': 'https://api.example.com/v1', 'context_window': True, 'max_tokens': 0})
        self.assertEqual(de.provider_limits(), (None, None))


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


class Pi(unittest.TestCase):
    SID = re.compile(r'^[A-Za-z0-9](?:[A-Za-z0-9._-]{6,78})[A-Za-z0-9]$')

    def test_new(self):
        out = convert('pi', 'pi-new.jsonl')
        self.assertEqual(out[0]['type'], 'system')
        self.assertEqual(out[0]['subtype'], 'init')
        self.assertRegex(out[0]['session_id'], self.SID)
        steps = [o for o in out if o['type'] == 'assistant' and o['message']['content'][0]['type'] == 'tool_use']
        self.assertEqual([s['message']['content'][0]['name'] for s in steps], ['Bash', 'Read'])
        self.assertEqual([s['message']['content'][0]['input']['description'] for s in steps], ['ls', 'Looking at the screen'])
        texts = [o['message']['content'][0]['text'] for o in out
                 if o['type'] == 'assistant' and o['message']['content'][0]['type'] == 'text']
        self.assertEqual(texts, ["I'll run `ls` and look at the screen.", 'The code text is `CODE: PINEAPPLE-7319`. The rectangle is red.'])
        self.assertEqual(out[-1]['subtype'], 'success')
        self.assertFalse(out[-1]['is_error'])
        self.assertEqual(out[-1]['result'], 'The code text is `CODE: PINEAPPLE-7319`. The rectangle is red.')
        self.assertEqual(out[-1]['session_id'], out[0]['session_id'])

    def test_resume_reuses_session(self):
        tr = de.Pi('pi-4f2c1a9b7d3e')
        self.assertEqual(tr.start(), [{'type': 'system', 'subtype': 'init', 'session_id': 'pi-4f2c1a9b7d3e'}])
        out = convert('pi', 'pi-new.jsonl', session='pi-4f2c1a9b7d3e')
        self.assertEqual(out[0]['session_id'], 'pi-4f2c1a9b7d3e')
        self.assertEqual(out[-1]['session_id'], 'pi-4f2c1a9b7d3e')

    def test_failure(self):
        out = convert('pi', 'pi-error.jsonl')
        self.assertEqual(out[-1]['subtype'], 'error')
        self.assertTrue(out[-1]['is_error'])
        self.assertEqual(out[-1]['result'], 'Provider returned 401: Invalid API key')

    def test_response_failure(self):
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.start()
        self.assertEqual(tr.feed({'type': 'response', 'command': 'prompt', 'success': False, 'error': {'message': 'bad request'}}), [])
        r = tr.end(1, '')
        self.assertTrue(r['is_error'])
        self.assertEqual(r['result'], 'bad request')

    def test_aborted_and_unsettled_turns_are_errors(self):
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'message_end', 'message': {'role': 'assistant', 'content': [], 'stopReason': 'aborted'}})
        tr.feed({'type': 'agent_settled'})
        self.assertEqual(tr.end(0, '')['result'], 'The turn was aborted')
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'message_end', 'message': {'role': 'assistant', 'content': [{'type': 'text', 'text': 'hi'}], 'stopReason': 'stop'}})
        r = tr.end(0, '')  # no agent_settled
        self.assertTrue(r['is_error'])
        self.assertEqual(r['result'], 'Pi ended before the turn finished')
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'agent_settled'})
        self.assertFalse(tr.end(0, '')['is_error'])
        self.assertFalse(tr.end(-15, '')['is_error'])  # settled: our shutdown kill isn't a failure

    def test_agent_settled_aborted_field_is_an_error(self):
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'agent_settled', 'aborted': True})
        r = tr.end(0, '')
        self.assertTrue(r['is_error'])
        self.assertEqual(r['result'], 'The turn was aborted')

    def test_error_stop_reason_is_tentative_until_agent_settled(self):
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'message_end', 'message': {'role': 'assistant', 'content': [], 'stopReason': 'error', 'errorMessage': 'rate limited'}})
        self.assertFalse(tr.done)
        self.assertIsNone(tr.error)  # a retry may still follow
        # The retry completes normally: the earlier error is cleared.
        tr.feed({'type': 'message_end', 'message': {'role': 'assistant', 'content': [{'type': 'text', 'text': 'ok'}], 'stopReason': 'stop'}})
        tr.feed({'type': 'agent_settled'})
        r = tr.end(0, '')
        self.assertFalse(r['is_error'])
        self.assertEqual(r['result'], 'ok')
        # Without a normal message, agent_settled reports the tentative error.
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'message_end', 'message': {'role': 'assistant', 'content': [], 'stopReason': 'error', 'errorMessage': 'rate limited'}})
        tr.feed({'type': 'agent_settled', 'aborted': True})
        r = tr.end(0, '')
        self.assertTrue(r['is_error'])
        self.assertEqual(r['result'], 'rate limited')

    def test_prompt_dispositions(self):
        # An extension or input handler consumed the prompt: no agent_settled follows, the turn is done.
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'response', 'command': 'prompt', 'success': True, 'data': {'disposition': 'handled'}})
        self.assertTrue(tr.done)
        self.assertFalse(tr.end(0, '')['is_error'])
        # Queued: Pi will run it; keep waiting for agent_settled.
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'response', 'command': 'prompt', 'success': True, 'data': {'disposition': 'queued'}})
        self.assertFalse(tr.done)
        # Responses to other commands (or other ids) are ignored, even failures.
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'response', 'command': 'get_state', 'success': False, 'error': {'message': 'not ours'}})
        self.assertFalse(tr.done)
        self.assertIsNone(tr.error)
        tr.feed({'type': 'response', 'id': '2', 'success': False, 'error': {'message': 'not ours either'}})
        self.assertFalse(tr.done)
        self.assertIsNone(tr.error)
        tr.feed({'type': 'response', 'id': '1', 'success': True, 'data': {'disposition': 'handled'}})
        self.assertTrue(tr.done)

    def test_tools_map_to_claude_tools(self):
        cases = [
            ('bash', {'command': '/bin/bash -lc shot'}, 'Bash', 'Looking at the screen'),
            ('bash', {'command': 'ls', 'description': 'Listing files'}, 'Bash', 'Listing files'),
            ('read', {'path': '/tmp/shot.png'}, 'Read', 'Looking at the screen'),
            ('read', {'path': '/root/notes.md'}, 'Read', 'Reading notes.md'),
            ('write', {'path': '/root/apps/x/index.html'}, 'Write', 'Writing index.html'),
            ('edit', {'path': '/root/notes.md'}, 'Edit', 'Editing notes.md'),
            ('grep', {'pattern': 'x'}, 'Grep', 'Searching files'),
            ('find', {'pattern': '*.md'}, 'Glob', 'Searching files'),
            ('ls', {'path': '/root'}, 'LS', 'Listing root'),
            ('mystery', {}, 'mystery', 'Using mystery'),
        ]
        for i, (tool, args, name, desc) in enumerate(cases):
            tr = de.Pi('pi-4f2c1a9b7d3e')
            out = tr.feed({'type': 'tool_execution_start', 'toolCallId': f'c{i}', 'toolName': tool, 'args': args})
            step = out[0]['message']['content'][0]
            self.assertEqual((step['type'], step['name'], step['input']['description']), ('tool_use', name, desc))

    def test_tool_calls_are_deduped_by_id(self):
        tr = de.Pi('pi-4f2c1a9b7d3e')
        tr.feed({'type': 'tool_execution_start', 'toolCallId': 'c1', 'toolName': 'bash', 'args': {'command': 'ls'}})
        out = tr.feed({'type': 'message_end', 'message': {'role': 'assistant', 'content': [
            {'type': 'toolCall', 'id': 'c1', 'name': 'bash', 'arguments': '{"command": "ls"}'}], 'stopReason': 'toolUse'}})
        self.assertEqual(out, [])

    def test_command(self):
        self.assertEqual(de.Pi.command('pi-4f2c1a9b7d3e', 'llama-3', 'xhigh'),
                         ['pi', '--mode', 'rpc', '--provider', 'droid-custom', '--model', 'llama-3', '--thinking', 'xhigh',
                          '--session-id', 'pi-4f2c1a9b7d3e'])
        self.assertEqual(de.Pi.command(None, 'llama-3'),
                         ['pi', '--mode', 'rpc', '--provider', 'droid-custom', '--model', 'llama-3'])
        # Only the levels Pi accepts are passed on.
        self.assertNotIn('--thinking', de.Pi.command('pi-4f2c1a9b7d3e', 'llama-3', 'extreme'))
        self.assertNotIn('--thinking', de.Pi.command('pi-4f2c1a9b7d3e', 'llama-3', ''))
        for level in ('off', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max'):
            c = de.Pi.command('pi-4f2c1a9b7d3e', 'llama-3', level)
            self.assertEqual(c[c.index('--thinking') + 1], level)

    def test_new_session_id_is_valid(self):
        sid = de.new_session_id()
        self.assertRegex(sid, self.SID)
        self.assertNotEqual(sid, de.new_session_id())


class PiSettings(unittest.TestCase):
    """Pi's models.json, written from Setup's custom provider, and Runner's missing-provider error."""

    def test_models_config(self):
        conf = de.pi_models_config('https://api.example.com/v1', 'llama-3', True)
        self.assertEqual(list(conf['providers']), ['droid-custom'])
        p = conf['providers']['droid-custom']
        self.assertEqual(p['baseUrl'], 'https://api.example.com/v1')
        self.assertEqual(p['api'], 'openai-completions')
        self.assertEqual(p['apiKey'], '$DROID_PROVIDER_API_KEY')
        self.assertEqual(p['models'], [{
            'id': 'llama-3', 'name': 'llama-3', 'reasoning': True, 'contextWindow': 32768, 'maxTokens': 4096,
            'input': ['text', 'image'], 'thinkingLevelMap': {'xhigh': 'high', 'max': 'high'}}])
        self.assertEqual(de.pi_models_config('http://10.0.2.2:11434/v1', 'm', False)['providers']['droid-custom']['apiKey'], 'droid')
        tuned = de.pi_models_config('https://api.example.com/v1', 'small', True, context_window=8000, max_tokens=2000)['providers']['droid-custom']['models'][0]
        self.assertEqual((tuned['contextWindow'], tuned['maxTokens']), (8000, 2000))
        capped = de.pi_models_config('https://api.example.com/v1', 'small', True, context_window=4000, max_tokens=8000)['providers']['droid-custom']['models'][0]
        self.assertEqual((capped['contextWindow'], capped['maxTokens']), (4000, 4000))

    def test_write_models_is_atomic(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, 'pi', 'models.json')
            de.write_pi_models('https://api.example.com/v1', 'llama-3', has_key=False, path=path)
            with open(path, encoding='utf-8') as f:
                self.assertEqual(json.load(f), de.pi_models_config('https://api.example.com/v1', 'llama-3', False))
            self.assertFalse(os.path.exists(path + '.new'))
            self.assertEqual([f for f in os.listdir(os.path.dirname(path)) if f.endswith('.new')], [])
            if os.name == 'posix':  # Windows doesn't keep POSIX mode bits
                self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)

    def test_write_models_leaves_unchanged_file_and_uses_own_temp_name(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, 'models.json')
            with open(path, 'w', encoding='utf-8') as f:
                f.write(json.dumps(de.pi_models_config('https://api.example.com/v1', 'llama-3', False)))
            with mock.patch.object(de.os, 'replace', side_effect=AssertionError('rewrote an unchanged file')):
                de.write_pi_models('https://api.example.com/v1', 'llama-3', has_key=False, path=path)
            seen = []
            real_replace = os.replace

            def spy(src, dst):
                seen.append(src)
                real_replace(src, dst)

            with mock.patch.object(de.os, 'replace', side_effect=spy), mock.patch.object(de.os, 'getpid', return_value=4242):
                de.write_pi_models('https://api.example.com/v1', 'other-model', has_key=False, path=path)
            self.assertEqual(seen, [path + '.4242.new'])
            with open(path, encoding='utf-8') as f:
                self.assertEqual(json.load(f), de.pi_models_config('https://api.example.com/v1', 'other-model', False))

    def test_runner_without_provider_is_a_setup_error(self):
        sent = []
        runner = de.Runner('pi', None, None)
        with mock.patch.object(de, 'read_provider', return_value=None), mock.patch.object(de, 'emit', side_effect=sent.append), \
                mock.patch.object(de.subprocess, 'Popen') as popen:
            runner.turn('hello', False)
        self.assertEqual(sent, [{'type': 'result', 'subtype': 'error', 'is_error': True, 'result': 'Set up a custom provider in Setup'}])
        popen.assert_not_called()

    def test_runner_without_model_is_a_setup_error(self):
        sent = []
        runner = de.Runner('pi', None, None)
        with mock.patch.object(de, 'read_provider', return_value=('https://api.example.com/v1', None, 'responses', 'k')), \
                mock.patch.object(de, 'emit', side_effect=sent.append), mock.patch.object(de.subprocess, 'Popen') as popen:
            runner.turn('hello', False)
        self.assertEqual(sent, [{'type': 'result', 'subtype': 'error', 'is_error': True, 'result': 'Set up a custom provider in Setup'}])
        popen.assert_not_called()

    def test_runner_with_invalid_provider_is_a_setup_error(self):
        sent = []
        runner = de.Runner('pi', None, None)
        with mock.patch.object(de, 'read_provider', side_effect=ValueError('bad json')), \
                mock.patch.object(de, 'emit', side_effect=sent.append), mock.patch.object(de.subprocess, 'Popen') as popen:
            runner.turn('hello', False)
        self.assertEqual(sent[-1]['result'], 'Set up a custom provider in Setup')
        self.assertTrue(sent[-1]['is_error'])
        popen.assert_not_called()

    def test_runner_model_override_wins(self):
        sent = []
        runner = de.Runner('pi', None, 'override-model')
        provider = ('https://api.example.com/v1', 'provider-model', 'responses', '')
        with mock.patch.object(de, 'read_provider', return_value=provider), mock.patch.object(de, 'provider_limits', return_value=(None, None)), \
                mock.patch.object(de, 'emit', side_effect=sent.append), \
                mock.patch.object(de, 'write_pi_models') as write, mock.patch.object(de.subprocess, 'Popen', side_effect=OSError('no pi')):
            runner.turn('hello', False)
        write.assert_called_once_with('https://api.example.com/v1', 'override-model', False, None, None)
        self.assertEqual(sent[0]['subtype'], 'init')
        self.assertRegex(sent[0]['session_id'], Pi.SID)
        self.assertTrue(sent[-1]['is_error'])
        self.assertEqual(sent[-1]['result'], 'Could not start pi: no pi')


class PiEndToEnd(unittest.TestCase):
    """turn_pi against a fake `pi` speaking the RPC protocol (POSIX: it needs an executable shell script)."""

    FAKE_PI = '''\
        #!/bin/sh
        printf '%s\\n' "$@" > "$FAKE_PI_ARGS"
        env | grep -E '^(PI_|DROID_PROVIDER)' | sort > "$FAKE_PI_ENV"
        IFS= read -r line
        printf '%s\\n' "$line" > "$FAKE_PI_PROMPT"
        printf '%s\\n' '{"type":"response","command":"prompt","success":true,"data":{"disposition":"started"}}'
        printf '%s\\n' '{"type":"message_end","message":{"role":"assistant","content":[{"type":"text","text":"answer from Pi"}],"stopReason":"stop"}}'
        printf '%s\\n' '{"type":"agent_settled"}'
        cat >/dev/null
        '''

    @unittest.skipUnless(os.name == 'posix', 'needs a POSIX shell')
    def test_turn_over_rpc(self):
        with tempfile.TemporaryDirectory() as d:
            bindir = os.path.join(d, 'bin')
            os.makedirs(bindir)
            fake = os.path.join(bindir, 'pi')
            with open(fake, 'w') as f:
                f.write(textwrap.dedent(self.FAKE_PI))
            os.chmod(fake, os.stat(fake).st_mode | stat.S_IXUSR)
            paths = {k: os.path.join(d, k) for k in ('args', 'env', 'prompt')}
            provider_json, provider_key = os.path.join(d, 'provider.json'), os.path.join(d, 'provider.key')
            models, agent_dir = os.path.join(d, 'pi', 'models.json'), os.path.join(d, 'pi')
            with open(provider_json, 'w') as f:
                json.dump({'base_url': 'https://api.example.com/v1', 'model': 'llama-3'}, f)
            with open(provider_key, 'w') as f:
                f.write('secret\n')
            sent = []
            env = {'PATH': bindir + os.pathsep + os.defpath, 'FAKE_PI_ARGS': paths['args'], 'FAKE_PI_ENV': paths['env'],
                   'FAKE_PI_PROMPT': paths['prompt']}
            with mock.patch.object(de, 'PROVIDER_JSON', provider_json), mock.patch.object(de, 'PROVIDER_KEY', provider_key), \
                    mock.patch.object(de, 'PI_MODELS_JSON', models), mock.patch.object(de, 'PI_AGENT_DIR', agent_dir), \
                    mock.patch.object(de, 'emit', side_effect=sent.append), mock.patch.dict(os.environ, env):
                runner = de.Runner('pi', None, 'override-model', 'max')
                runner.turn('hello Pi', False)
            init, result = sent[0], sent[-1]
            self.assertEqual((init['type'], init['subtype']), ('system', 'init'))
            sid = init['session_id']
            self.assertRegex(sid, Pi.SID)
            self.assertEqual(result['subtype'], 'success')
            self.assertTrue(result['is_error'] is False)
            self.assertEqual(result['result'], 'answer from Pi')
            self.assertEqual(result['session_id'], sid)
            self.assertTrue(any(o['type'] == 'assistant' and o['message']['content'][0]['text'] == 'answer from Pi' for o in sent))
            with open(paths['args']) as f:
                argv = f.read().splitlines()
            self.assertEqual(argv, ['--mode', 'rpc', '--provider', 'droid-custom', '--model', 'override-model',
                                    '--thinking', 'max', '--session-id', sid])
            with open(paths['env']) as f:
                child_env = f.read().splitlines()
            self.assertIn('PI_CODING_AGENT_DIR=' + agent_dir, child_env)
            self.assertIn('PI_OFFLINE=1', child_env)
            self.assertIn('DROID_PROVIDER_API_KEY=secret', child_env)
            with open(paths['prompt']) as f:
                self.assertEqual(json.load(f), {'id': '1', 'type': 'prompt', 'message': 'hello Pi'})
            with open(models) as f:
                conf = json.load(f)['providers']['droid-custom']
            self.assertEqual(conf['baseUrl'], 'https://api.example.com/v1')
            self.assertEqual(conf['apiKey'], '$DROID_PROVIDER_API_KEY')
            self.assertEqual(conf['models'][0]['id'], 'override-model')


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
            import time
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
