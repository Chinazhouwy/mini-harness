import sqlite3
import unittest
from portfolio_import import ingest


class PortfolioTest(unittest.TestCase):
    def test_platform_dates_and_duplicates(self):
        db = sqlite3.connect(":memory:")
        a = ["2025-01-01","支付宝","户01","000001","测试","A",None,None,None,12000,None,"截图"]
        b = [a[0],"理财通",*a[2:]]
        c = ["2025-01-02",*a[1:]]
        ingest(db,[a,b,c])
        ingest(db,[a,b])
        self.assertEqual(db.execute("SELECT count(*) FROM daily_positions").fetchone()[0],3)
        self.assertEqual(db.execute("SELECT pool,day FROM latest_positions ORDER BY pool").fetchall(),
                         [("支付宝",c[0]),("理财通",b[0])])
        with self.assertRaises(ValueError):
            ingest(db,[["2025-02-02",*a[1:]], [*b[:-1],"冲突"]])
        self.assertEqual(db.execute("SELECT count(*) FROM daily_positions").fetchone()[0],3)
        db.close()
