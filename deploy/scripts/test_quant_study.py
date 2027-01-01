import unittest
from unittest.mock import patch
import quant_study as q

class StudyTests(unittest.TestCase):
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
