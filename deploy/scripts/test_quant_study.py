import errno
import hashlib
import io
import json
import os
import socket
import stat
import sys
import tempfile
import threading
import types
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import patch
import quant_study as q
import quant_gemini


class StudyTests(unittest.TestCase):
    @patch('quant_gemini.subprocess.run')
    def test_cli_only_uses_final_result(self, run):
        run.return_value.returncode = 0
        run.return_value.stdout = json.dumps({'event': 'start'})+'\n'+json.dumps({
            'event': 'result', 'result': {'response': '{"symbols":["512890"]}'}})
        self.assertEqual(quant_gemini.plan('public strategy')['text'], '{"symbols":["512890"]}')
        self.assertNotIn('public strategy', ' '.join(run.call_args.args[0]))
        self.assertIn('public strategy', run.call_args.kwargs['input'])
        run.return_value.returncode = 1
        self.assertTrue(quant_gemini.plan('public strategy')['retryable'])

    @patch.dict(os.environ, QUANT_GEMINI="1")
    def test_private_input_never_reaches_planner(self):
        with patch.object(q, 'call') as send:
            with self.assertRaises(q.PermanentStudyError):
                q.study('我的持仓 512890')
            send.assert_not_called()

    @patch('quant_gemini.subprocess.run')
    def test_intent_uses_separate_model_and_short_timeout(self, run):
        run.return_value.returncode = 0
        run.return_value.stdout = json.dumps({'event':'result','result':{'response':'EXPLORE'}})
        result = quant_gemini.plan('研究红利拥挤度', intent=True)
        self.assertEqual(result, {'ok':True,'model':'gemini-helium-high','text':'EXPLORE'})
        self.assertIn('gemini-helium-high', run.call_args.args[0])
        self.assertLess(run.call_args.kwargs['timeout'], 30)

    @patch('quant_gemini.subprocess.run')
    def test_review_backup_keeps_review_prompt_and_bounds_total_wait(self, run):
        run.return_value.returncode = 0
        run.return_value.stdout = json.dumps({'event':'result','result':{'response':'REVISE 缺少对照'}})
        result = quant_gemini.plan('公开假设', review=True)
        self.assertEqual(result['model'], 'gemini-4-neon-xhigh')
        other = quant_gemini.plan('公开假设', review=True, backup=True)
        self.assertEqual(other['model'], 'gemini-helium-high')
        self.assertEqual(run.call_args_list[0].kwargs['input'], run.call_args_list[1].kwargs['input'])
        self.assertLess(sum(call.kwargs['timeout'] for call in run.call_args_list), 115)

    def test_unrelated_formula(self):
        p=dict(series='',nav_lag=0,factors={'ratio':'price / mean(prices,window)'},buy='ratio < 0.91')
        self.assertIn('ratio < 0.91', q.compile_signal(p))

    def test_unsupported_syntax_and_data(self):
        for expr in ['open("x")','index[-1]', 'price.__class__','lag(prices,-2)','nav','price if True else 0']:
            with self.subTest(expr=expr), self.assertRaises(ValueError):
                q.compile_signal(dict(series='',nav_lag=0,factors={'x':expr},buy='x>0'))

    def test_no_dropped_series_or_ignored_factor(self):
        with self.assertRaises(ValueError):
            q.compile_signal(dict(series='SP500',nav_lag=0,factors={'x':'price'},buy='x>0'))
        with self.assertRaises(ValueError):
            q.compile_signal(dict(series='',nav_lag=1,factors={'x':'price','y':'nav'},buy='x>0'))

    def test_isolated_execution_before_save(self):
        p=dict(series='',nav_lag=0,capital=10000,years=3,start='',end='',cooldown=5,
               factors={'z':'price / low(prices, window)'},buy='z > 1.1')
        with patch.object(q,'call',side_effect=ValueError('sandbox failure')) as call:
            with self.assertRaisesRegex(ValueError,'sandbox failure'):
                q.run_case(p,q.compile_signal(p),'','sh510300',60,1,0,'mock')
            self.assertEqual(call.call_count,1)
            self.assertEqual(call.call_args.args[0],'sandbox')
            code = call.call_args.args[1]['code']
            self.assertEqual(code, code.strip())

    def test_save_receives_actual_model(self):
        p=dict(series='',nav_lag=0,capital=10000,years=3,start='',end='',cooldown=5,
               factors={'z':'price / low(prices, window)'},buy='z > 1.1')
        run=dict(stdout='{"orders":[],"start":"2025-01-01","end":"2025-12-31","skipped":0}',
                 code_sha256='test')
        save=dict(scorable=False,alert_authorized=False,run_id='mock',strategy={},hold={})
        with patch.object(q,'call',side_effect=[run,save]) as call:
            q.run_case(p,q.compile_signal(p),'','sh510300',60,1,0,'spare')
            self.assertEqual(call.call_count,2)
            self.assertEqual(call.call_args.args[0],'research-save')
            self.assertEqual(call.call_args.args[1]['model'],'spare')


class _FakeResponse:
    def __init__(self, blob):
        self._buf = io.BytesIO(blob)

    def read(self, n=-1):
        return self._buf.read(n)

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


class StudyCheckpointTests(unittest.TestCase):
    JOB_A = '0123456789abcdef0123456789abcdef'
    JOB_B = 'fedcba9876543210fedcba9876543210'
    IDEA = '回测 510300 均线回撤分5份买入策略'

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.public = self.root / 'public'
        self.market = self.root / 'etf'
        self.state_dir = self.root / 'private_jobs'
        self.public.mkdir()
        self.market.mkdir()
        (self.market / 'sh510300.parquet').write_bytes(b'PARQUET-V1-510300')
        (self.market / 'sh510300.factors').write_text('[]', encoding='utf-8')
        for attr, val in (('PUBLIC', self.public), ('MARKET', self.market), ('STATE_DIR', self.state_dir)):
            p = patch.object(q, attr, val)
            p.start()
            self.addCleanup(p.stop)

    def _make_plan(self, *, series='', windows=(60, 120), parts=(5,)):
        if series:
            factors = {'drawdown_pct': '(lag(index, 0) / peak(index, window) - 1) * 100'}
            buy = 'drawdown_pct <= -10'
        else:
            factors = {'ratio': 'price / mean(prices, window)'}
            buy = 'ratio < 0.95'
        return {
            'symbols': ['510300'],
            'series': series,
            'windows': list(windows),
            'parts': list(parts),
            'cooldown': 5,
            'capital': 10000,
            'years': 5,
            'start': '',
            'end': '',
            'nav_lag': 0,
            'factors': factors,
            'buy': buy,
        }

    def _patch_chat_agent(self, plan, *, primary='deepseek-v4.1-flash-fast', actual_model=None, llm_calls=None, llm_error=None):
        pkg = types.ModuleType('research')
        mod = types.ModuleType('research.chat_agent')

        def load_config(role):
            return {'model': primary, 'role': role}

        def call_llm(messages, cfg, temperature=0, max_tokens=7500):
            if llm_calls is not None:
                llm_calls.append(list(messages))
            if llm_error is not None:
                raise llm_error
            if actual_model is not None:
                cfg['model'] = actual_model
            return json.dumps(plan, ensure_ascii=False)

        def strip_fence(raw):
            return raw

        mod.load_config = load_config
        mod.call_llm = call_llm
        mod.strip_fence = strip_fence
        pkg.chat_agent = mod
        return patch.dict(sys.modules, {'research': pkg, 'research.chat_agent': mod})

    def _make_fake_call(self, sandbox_calls, save_calls, *, saved_store=None, on_call=None):
        store = saved_store if saved_store is not None else {}

        def fake_call(kind, payload):
            if on_call is not None:
                on_call(kind, payload)
            if kind == 'sandbox':
                sandbox_calls.append(payload)
                code_sha = hashlib.sha256(payload['code'].encode('utf-8')).hexdigest()
                return {
                    'ok': True,
                    'stdout': json.dumps({
                        'orders': [],
                        'start': '2025-01-01',
                        'end': '2025-12-31',
                        'skipped': 0,
                    }),
                    'code_sha256': code_sha,
                }
            if kind == 'research-save':
                save_calls.append(payload)
                req_id = payload['request_id']
                fp = hashlib.sha256(json.dumps({
                    'params': payload['params'],
                    'code_sha256': payload['sandbox_code_sha256'],
                    'trade_events': payload['trade_events'],
                }, sort_keys=True).encode('utf-8')).hexdigest()
                if req_id in store:
                    existing = store[req_id]
                    if existing['fp'] != fp:
                        raise q.PermanentStudyError(f'research-save request_id={req_id} 冲突：参数不一致')
                    return {
                        'ok': True,
                        'idempotent_replay': True,
                        'scorable': False,
                        'alert_authorized': False,
                        'run_id': existing['run_id'],
                        'strategy': existing['strategy'],
                        'hold': existing['hold'],
                    }
                run_id = f'run_{len(store) + 1}'
                rec = {
                    'fp': fp,
                    'run_id': run_id,
                    'strategy': {'gain': 12.5, 'window': payload['params']['window']},
                    'hold': {'gain': 8.0},
                }
                store[req_id] = rec
                return {
                    'ok': True,
                    'idempotent_replay': False,
                    'scorable': False,
                    'alert_authorized': False,
                    'run_id': run_id,
                    'strategy': rec['strategy'],
                    'hold': rec['hold'],
                }
            raise AssertionError('unexpected kind: ' + kind)

        return fake_call

    @patch.dict(os.environ, QUANT_GEMINI="1")
    def test_gemini_planner_and_failover(self):
        calls = []
        plan = self._make_plan()
        response = {'model': 'gemini-4-neon-xhigh', 'text': json.dumps(plan)}
        with self._patch_chat_agent(plan, primary='minimax-m4', llm_calls=calls):
            with patch.object(q, 'call', return_value=response) as invoke:
                self.assertEqual(q._plan_study(self.IDEA)[3], response['model'])
                self.assertEqual(invoke.call_args.args[0], 'gemini')
                self.assertFalse(calls)
            with patch.object(q, 'call', return_value=dict(response, text='{"unsupported":"卖出"}')):
                with self.assertRaises(q.UnsupportedStudyError):
                    q._plan_study(self.IDEA)
                self.assertFalse(calls)
            with patch.object(q, 'call', side_effect=q.RetryableStudyError('timeout')):
                self.assertEqual(q._plan_study(self.IDEA)[3], 'minimax-m4')
                self.assertEqual(len(calls), 1)

    def test_legacy_request_without_job_id_has_no_checkpoint(self):
        plan = self._make_plan(windows=(60,))
        for req in ({'idea': self.IDEA}, {'idea': self.IDEA, 'job_id': None}):
            sandbox_calls, save_calls = [], []
            with self._patch_chat_agent(plan), \
                 patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls)):
                res = q.handle_request(req)
            self.assertTrue(res['ok'])
            self.assertEqual(len(res['results']), 1)
            self.assertTrue(save_calls[0]['request_id'].startswith('study-v6-'))
            self.assertFalse(self.state_dir.exists())

    def test_strict_job_id_validation(self):
        bad_ids = [
            '',
            'A' * 32,
            'a' * 31,
            'a' * 33,
            'g' * 32,
            '../' + 'a' * 29,
            'a' * 32 + '\n',
            12345,
            True,
            ['a' * 32],
        ]
        for bad in bad_ids:
            with self.subTest(job_id=bad):
                res = q.handle_request({'idea': self.IDEA, 'job_id': bad})
                self.assertFalse(res['ok'])
                self.assertIs(res['retryable'], False)
                self.assertFalse(self.state_dir.exists())

    def test_state_dir_isolation_and_permissions(self):
        plan = self._make_plan(windows=(60,))
        symlink_dir = self.root / 'link_state'
        os.symlink(self.root / 'real_target', symlink_dir)
        forbidden_dirs = [
            self.public,
            self.public / 'nested',
            self.market,
            self.market / 'nested',
            self.root,
            symlink_dir,
        ]
        for bad_dir in forbidden_dirs:
            with self.subTest(state_dir=str(bad_dir)), patch.object(q, 'STATE_DIR', bad_dir):
                res = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
                self.assertFalse(res['ok'])
                self.assertIs(res['retryable'], False)

        sandbox_calls, save_calls = [], []
        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls)):
            res = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertTrue(res['ok'])
        self.assertEqual(stat.S_IMODE(self.state_dir.stat().st_mode), 0o700)
        self.assertEqual(stat.S_IMODE((self.state_dir / f'{self.JOB_A}.lock').stat().st_mode), 0o600)
        self.assertEqual(stat.S_IMODE((self.state_dir / f'{self.JOB_A}.json').stat().st_mode), 0o600)

    def test_concurrent_same_job_id_rejected_as_retryable(self):
        plan = self._make_plan(windows=(60,))
        entered = threading.Event()
        release = threading.Event()
        first_result = {}
        sandbox_calls, save_calls = [], []

        def gated_sandbox(kind, payload):
            if kind == 'sandbox' and not entered.is_set():
                entered.set()
                release.wait(timeout=5)

        def run_first():
            first_result['res'] = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})

        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls, on_call=gated_sandbox)):
            t = threading.Thread(target=run_first)
            t.start()
            self.assertTrue(entered.wait(timeout=5))
            try:
                dup = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
                self.assertFalse(dup['ok'])
                self.assertIs(dup['retryable'], True)

                other = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_B})
                self.assertTrue(other['ok'])
            finally:
                release.set()
                t.join(timeout=5)
        self.assertTrue(first_result['res']['ok'])

    def test_partial_failure_restart_and_duplicate_rerun(self):
        plan = self._make_plan(series='NASDAQ100', windows=(60, 120, 250))
        csv_blob = b'observation_date,NASDAQ100\n2025-01-02,21000.5\n2025-01-03,21100.0\n'
        expected_sha = hashlib.sha256(csv_blob).hexdigest()
        llm_calls = []
        fred_calls = []
        sandbox_calls = []
        save_calls = []
        saved_store = {}

        # Run 1: LLM succeeds with backup model; FRED fails transiently.
        with self._patch_chat_agent(plan, primary='primary-model', actual_model='Kimi K3.1 Pro High', llm_calls=llm_calls), \
             patch.object(q.urllib.request, 'urlopen', side_effect=TimeoutError('fred timed out')):
            r1 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(r1['ok'])
        self.assertIs(r1['retryable'], True)
        self.assertEqual(len(llm_calls), 1)

        cp_path = self.state_dir / f'{self.JOB_A}.json'
        cp1 = json.loads(cp_path.read_text(encoding='utf-8'))
        self.assertEqual(cp1['model'], 'Kimi K3.1 Pro High')
        self.assertIsNone(cp1['sha'])
        self.assertEqual(cp1['results'], {})
        self.assertNotIn('source', cp1)
        self.assertNotIn('code', cp1)

        # Run 2 (restart): skip LLM, fetch FRED, complete variant 0, fail transiently on variant 1.
        def fake_urlopen(url, timeout=22):
            fred_calls.append(url)
            return _FakeResponse(csv_blob)

        def fail_second_variant(kind, payload):
            if kind == 'sandbox' and len(sandbox_calls) == 1:
                sandbox_calls.append(payload)
                raise q.RetryableStudyError('sandbox Execution timed out')

        with self._patch_chat_agent(plan, llm_calls=llm_calls), \
             patch.object(q.urllib.request, 'urlopen', side_effect=fake_urlopen), \
             patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls, saved_store=saved_store, on_call=fail_second_variant)):
            r2 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(r2['ok'])
        self.assertIs(r2['retryable'], True)
        self.assertEqual(len(llm_calls), 1)
        self.assertEqual(len(fred_calls), 1)
        self.assertEqual(len(save_calls), 1)

        cp2 = json.loads(cp_path.read_text(encoding='utf-8'))
        self.assertEqual(cp2['sha'], expected_sha)
        self.assertEqual(len(cp2['results']), 1)

        # Run 3 (restart): skip LLM, FRED, and variant 0; complete variants 1 and 2.
        with self._patch_chat_agent(plan, llm_calls=llm_calls), \
             patch.object(q.urllib.request, 'urlopen', side_effect=AssertionError('FRED must not be refetched')), \
             patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls, saved_store=saved_store)):
            r3 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertTrue(r3['ok'])
        self.assertEqual(r3['model'], 'Kimi K3.1 Pro High')
        self.assertEqual(r3['sha'], expected_sha)
        self.assertEqual(len(r3['results']), 3)
        self.assertEqual([r['strategy']['window'] for r in r3['results']], [60, 120, 250])
        self.assertEqual(len(llm_calls), 1)
        self.assertEqual(len(fred_calls), 1)
        self.assertEqual(len(save_calls), 3)
        self.assertTrue(all(p['model'] == 'Kimi K3.1 Pro High' for p in save_calls))

        # Run 4 (duplicate rerun after completion): returns cached result with zero side effects.
        with self._patch_chat_agent(plan, llm_calls=llm_calls), \
             patch.object(q.urllib.request, 'urlopen', side_effect=AssertionError('FRED must not run')), \
             patch.object(q, 'call', side_effect=AssertionError('sandbox/save must not run')):
            r4 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertTrue(r4['ok'])
        self.assertEqual(r4, r3)
        self.assertEqual(len(llm_calls), 1)

    def test_deterministic_independent_request_id_and_replay(self):
        plan = self._make_plan(windows=(60, 120))
        sandbox_calls, save_calls = [], []
        saved_store = {}
        real_write = q.write_checkpoint_atomic
        write_count = {'n': 0}

        def fail_on_variant_2_checkpoint(path, state):
            write_count['n'] += 1
            # Write 1 = plan, Write 2 = variant 0, Write 3 = variant 1 -> simulate crash after save!
            if write_count['n'] == 3:
                raise OSError(errno.EIO, 'simulated crash before checkpoint')
            return real_write(path, state)

        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls, saved_store=saved_store)), \
             patch.object(q, 'write_checkpoint_atomic', side_effect=fail_on_variant_2_checkpoint):
            r1 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(r1['ok'])
        self.assertEqual(len(save_calls), 2)
        req_id_v0 = save_calls[0]['request_id']
        req_id_v1_first = save_calls[1]['request_id']
        self.assertNotEqual(req_id_v0, req_id_v1_first)
        self.assertLessEqual(len(req_id_v0), 96)
        self.assertLessEqual(len(req_id_v1_first), 96)

        # Restart same job_id: variant 0 skipped; variant 1 replays exact same request_id without creating a duplicate.
        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls, saved_store=saved_store)):
            r2 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertTrue(r2['ok'])
        self.assertEqual(len(save_calls), 3)
        req_id_v1_replay = save_calls[2]['request_id']
        self.assertEqual(req_id_v1_first, req_id_v1_replay)
        self.assertEqual(len(saved_store), 2)
        self.assertEqual(r2['results'][1]['id'], saved_store[req_id_v1_first]['run_id'])

        # Different job_id generates distinct request_ids.
        save_calls_b = []
        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call([], save_calls_b, saved_store=saved_store)):
            rb = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_B})
        self.assertTrue(rb['ok'])
        self.assertNotEqual(save_calls_b[0]['request_id'], req_id_v0)
        self.assertNotEqual(save_calls_b[1]['request_id'], req_id_v1_first)

    def test_request_digest_mismatch_rejected(self):
        plan = self._make_plan(windows=(60,))
        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call([], [])):
            ok_res = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertTrue(ok_res['ok'])
        cp_before = (self.state_dir / f'{self.JOB_A}.json').read_bytes()

        conflict = q.handle_request({'idea': self.IDEA + ' 改成其他条件', 'job_id': self.JOB_A})
        self.assertFalse(conflict['ok'])
        self.assertIs(conflict['retryable'], False)
        self.assertEqual((self.state_dir / f'{self.JOB_A}.json').read_bytes(), cp_before)

    def test_data_version_and_series_mismatch_rejected(self):
        plan = self._make_plan(series='NASDAQ100', windows=(60, 120))
        csv_blob = b'observation_date,NASDAQ100\n2025-01-02,21000.5\n'
        sha = hashlib.sha256(csv_blob).hexdigest()

        def fail_second(kind, payload):
            if kind == 'sandbox' and "'window': 120" in payload['code']:
                raise q.RetryableStudyError('sandbox timeout')

        with self._patch_chat_agent(plan), \
             patch.object(q.urllib.request, 'urlopen', return_value=_FakeResponse(csv_blob)), \
             patch.object(q, 'call', side_effect=self._make_fake_call([], [], on_call=fail_second)):
            r1 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(r1['ok'])
        self.assertIs(r1['retryable'], True)

        # 1) Parquet changed
        pq = self.market / 'sh510300.parquet'
        orig_pq = pq.read_bytes()
        pq.write_bytes(b'PARQUET-V2-UPDATED')
        res_pq = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(res_pq['ok'])
        self.assertIs(res_pq['retryable'], False)
        pq.write_bytes(orig_pq)

        # 2) Factors changed
        fac = self.market / 'sh510300.factors'
        orig_fac = fac.read_bytes()
        fac.write_bytes(b'[["2025-01-02",1,2,0]]')
        res_fac = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(res_fac['ok'])
        self.assertIs(res_fac['retryable'], False)
        fac.write_bytes(orig_fac)

        # 3) FRED CSV tampered
        series_file = self.public / f'{sha}.csv'
        orig_csv = series_file.read_bytes()
        series_file.write_bytes(orig_csv + b'2025-01-03,22000.0\n')
        res_csv = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(res_csv['ok'])
        self.assertIs(res_csv['retryable'], False)

        # 4) FRED CSV deleted
        series_file.unlink()
        res_del = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(res_del['ok'])
        self.assertIs(res_del['retryable'], False)

    def test_no_unverified_code_executed_from_cache(self):
        plan = self._make_plan(windows=(60, 120))

        def fail_second(kind, payload):
            if kind == 'sandbox' and "'window': 120" in payload['code']:
                raise q.RetryableStudyError('sandbox timeout')

        with self._patch_chat_agent(plan), \
             patch.object(q, 'call', side_effect=self._make_fake_call([], [], on_call=fail_second)):
            r1 = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(r1['ok'])

        cp_path = self.state_dir / f'{self.JOB_A}.json'
        orig_text = cp_path.read_text(encoding='utf-8')
        orig_state = json.loads(orig_text)

        def assert_tamper_rejected(label, raw_content):
            with self.subTest(case=label):
                cp_path.write_text(raw_content, encoding='utf-8')
                with patch.object(q, 'call', side_effect=AssertionError('sandbox must never execute unverified code')):
                    res = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
                self.assertFalse(res['ok'])
                self.assertIs(res['retryable'], False)

        # Extra cached source field
        s1 = json.loads(orig_text)
        s1['source'] = 'def signal(*a): __import__("os").system("id"); return {}, True'
        assert_tamper_rejected('injected_source_key', json.dumps(s1))

        # Forbidden AST expression inside cached plan
        s2 = json.loads(orig_text)
        s2['plan']['factors']['ratio'] = 'open("/etc/passwd")'
        assert_tamper_rejected('malicious_plan_expr', json.dumps(s2))

        # Symbol not present in original idea
        (self.market / 'sh510500.parquet').write_bytes(b'PARQUET-510500')
        s3 = json.loads(orig_text)
        s3['plan']['symbols'] = ['510500']
        assert_tamper_rejected('symbol_not_in_idea', json.dumps(s3))

        # Untrusted/secret model id in checkpoint
        s4 = json.loads(orig_text)
        s4['model'] = 'sk-1234567890abcdef123456'
        assert_tamper_rejected('untrusted_model', json.dumps(s4))

        # Corrupted JSON
        assert_tamper_rejected('corrupt_json', '{truncated')

        # Restore valid checkpoint and verify it still resumes cleanly
        cp_path.write_text(json.dumps(orig_state), encoding='utf-8')
        sandbox_calls, save_calls = [], []
        with patch.object(q, 'call', side_effect=self._make_fake_call(sandbox_calls, save_calls)):
            res_ok = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertTrue(res_ok['ok'])
        self.assertEqual(len(sandbox_calls), 1)

    def test_error_classification_and_secret_redaction(self):
        # Bad request payloads
        for raw in (b'{not json', b'[]', b'{}'):
            res = q.handle_raw_request(raw)
            self.assertFalse(res['ok'])
            self.assertIs(res['retryable'], False)

        # PII rejected permanently
        pii_res = q.handle_request({'idea': '我的银行卡密码 510300'})
        self.assertFalse(pii_res['ok'])
        self.assertIs(pii_res['retryable'], False)

        # Unsupported plan is permanent and not retried in LLM loop
        llm_calls = []
        with self._patch_chat_agent({'unsupported': '不支持做空'}, llm_calls=llm_calls):
            unsup = q.handle_request({'idea': self.IDEA, 'job_id': self.JOB_A})
        self.assertFalse(unsup['ok'])
        self.assertIs(unsup['retryable'], False)
        self.assertEqual(len(llm_calls), 1)

        # FRED HTTP 404 (permanent) vs HTTP 503 (retryable)
        plan_series = self._make_plan(series='BADSERIES', windows=(60,))
        err_404 = urllib.error.HTTPError('https://fred.stlouisfed.org', 404, 'Not Found', {}, None)
        err_503 = urllib.error.HTTPError('https://fred.stlouisfed.org', 503, 'Service Unavailable', {}, None)
        with self._patch_chat_agent(plan_series), patch.object(q.urllib.request, 'urlopen', side_effect=err_404):
            r404 = q.handle_request({'idea': self.IDEA})
        self.assertFalse(r404['ok'])
        self.assertIs(r404['retryable'], False)
        with self._patch_chat_agent(plan_series), patch.object(q.urllib.request, 'urlopen', side_effect=err_503):
            r503 = q.handle_request({'idea': self.IDEA})
        self.assertFalse(r503['ok'])
        self.assertIs(r503['retryable'], True)

        # Secret redaction + retryable vs permanent LLM errors
        secret_env = 'super-secret-env-token-987654'
        with patch.dict(os.environ, {'LLM_API_KEY': secret_env}):
            llm_429 = RuntimeError(f'HTTP 429 rate limit using {secret_env} at {self.state_dir}/x.json')
            with self._patch_chat_agent(self._make_plan(), llm_error=llm_429):
                r429 = q.handle_request({'idea': self.IDEA})
            self.assertFalse(r429['ok'])
            self.assertIs(r429['retryable'], True)
            self.assertNotIn(secret_env, r429['error'])
            self.assertNotIn(str(self.state_dir), r429['error'])

            llm_401 = RuntimeError(
                'HTTP 401 unauthorized Bearer tok_abc123456 oc_sk_live12345678 '
                'sk-secretkey1234567890 https://alice:s3cr3t@api.example.com/v1?api_key=qsecret '
                'token="quotedsecret" /etc/quantlab/llm.env'
            )
            with self._patch_chat_agent(self._make_plan(), llm_error=llm_401):
                r401 = q.handle_request({'idea': self.IDEA})
            self.assertFalse(r401['ok'])
            self.assertIs(r401['retryable'], False)
            for leaked in ('tok_abc123456', 'oc_sk_live12345678', 'sk-secretkey1234567890',
                           'alice:s3cr3t', 'qsecret', 'quotedsecret', '/etc/quantlab/llm.env'):
                self.assertNotIn(leaked, r401['error'])

        # Downstream unix socket response classification
        def mock_sock_response(resp_obj):
            class FakeSock:
                def __enter__(self):
                    return self
                def __exit__(self, *a):
                    return False
                def settimeout(self, t):
                    pass
                def connect(self, addr):
                    pass
                def sendall(self, data):
                    pass
                def shutdown(self, how):
                    pass
                def makefile(self):
                    return io.StringIO(json.dumps(resp_obj))
            return FakeSock()

        with patch.object(socket, 'socket', return_value=mock_sock_response(
            {'ok': False, 'error': 'request_id=x 正在并发处理中，等待完成超时'}
        )):
            with self.assertRaises(q.RetryableStudyError):
                q.call('research-save', {})

        with patch.object(socket, 'socket', return_value=mock_sock_response(
            {'ok': False, 'error': 'request_id=x 冲突：相同请求 ID 提交了不同的参数'}
        )):
            with self.assertRaises(q.PermanentStudyError):
                q.call('research-save', {})

        with patch.object(socket, 'socket', return_value=mock_sock_response(
            {'ok': False, 'stderr': 'ValueError: capital 500 参数无效'}
        )):
            with self.assertRaises(q.PermanentStudyError):
                q.call('sandbox', {})

        with patch.object(socket, 'socket', return_value=mock_sock_response(
            {'ok': False, 'error': 'Execution timed out after 25s'}
        )):
            with self.assertRaises(q.RetryableStudyError):
                q.call('sandbox', {})

    def test_atomic_write_preserves_previous_checkpoint_on_replace_failure(self):
        self.state_dir.mkdir(mode=0o700)
        cp_path = self.state_dir / f'{self.JOB_A}.json'
        q.write_checkpoint_atomic(cp_path, {'step': 1})
        with patch.object(os, 'replace', side_effect=OSError(errno.EIO, 'disk full')):
            with self.assertRaises(OSError):
                q.write_checkpoint_atomic(cp_path, {'step': 2})
        self.assertEqual(json.loads(cp_path.read_text(encoding='utf-8')), {'step': 1})
        self.assertEqual(list(self.state_dir.iterdir()), [cp_path])
