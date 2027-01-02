import datetime
import sqlite3
import unittest
from decimal import Decimal
from portfolio_import import ingest
from portfolio_marks import update


class MarkTest(unittest.TestCase):
    def test_revaluation_not_trade_or_snapshot(self):
        d=sqlite3.connect(':memory:')
        row=['2026-12-29','支付宝','户01','005698','测试','A','100','1.9','2026-12-29',19000,None,'截图']
        ingest(d,[row, [*row[:3],'012345','测试','A',None,*row[7:]]])
        day=datetime.date(2026,12,31)
        price=lambda *_: (day,Decimal('1.8123'))
        for _ in range(2):
            self.assertEqual(update(d,day,price),0)
        self.assertEqual(d.execute('select sum(estimate_cents) from daily_marks').fetchone()[0],18123)
        self.assertEqual(d.execute('select count(*) from daily_positions').fetchone()[0],2)
        d.execute("insert into daily_operations values('2026-12-30','支付宝','005698','卖出','1',180,'1','测试')")
        d.commit()
        update(d,day,price)
        self.assertEqual(d.execute('select count(estimate_cents) from daily_marks').fetchone()[0],0)
        d.close()
