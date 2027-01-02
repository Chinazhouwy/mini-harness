"""Daily estimates only. Never mutate the imported ledger or infer transactions."""
import datetime as dt
import json
import os
import sqlite3
import sys
import urllib.request
from decimal import Decimal, ROUND_HALF_UP
from zoneinfo import ZoneInfo

SCHEMA = """
CREATE TABLE IF NOT EXISTS daily_marks(
 run_day TEXT, pool TEXT, sub TEXT, code TEXT, share_class TEXT, snapshot_day TEXT,
 price_day TEXT, price TEXT, estimate_cents INTEGER, reason TEXT NOT NULL,
 PRIMARY KEY(run_day,pool,sub,code,share_class));
"""
# These four are money funds. The service reports income per 10,000 units, not NAV.
MONEY = {'000509','017171','000686','000359'}


def fetch(code, listed):
    if listed:
        symbol = ('sz' if code.startswith('15') else 'sh') + code
        with urllib.request.urlopen('https://qt.gtimg.cn/q='+symbol,timeout=8) as response:
            row = response.read(32768).decode('gbk').split('~')
        if len(row)<31 or row[2]!=code:
            raise ValueError("quote mismatch")
        stamp = dt.datetime.strptime(row[30],'%Y%m%d%H%M%S')
        if stamp.hour < 15:
            raise ValueError("not a closing quote")
        return stamp.date(),Decimal(row[3])
    req=urllib.request.Request('https://api.fund.eastmoney.com/f10/lsjz?fundCode='+code+'&pageIndex=1&pageSize=1',
                               headers={'Referer':'https://fundf10.eastmoney.com/','User-Agent':'Mozilla/5.0'})
    with urllib.request.urlopen(req,timeout=8) as response:
        row=json.load(response)['Data']['LSJZList'][0]
    return dt.date.fromisoformat(row['FSRQ']),Decimal(row['DWJZ'])


def update(db, today, quote=fetch):
    db.row_factory=sqlite3.Row
    db.executescript(SCHEMA)
    inputs="""SELECT p.*, EXISTS(SELECT 1 FROM daily_operations o
              WHERE o.pool=p.pool AND o.code=p.code AND o.day>=p.day) pending FROM latest_positions p
              ORDER BY pool,code,sub,share_class"""
    rows=[dict(r) for r in db.execute(inputs)]
    if not rows:
        raise ValueError("no snapshots")
    marks=[]
    failures=0
    for r in rows:
        code=r['code']
        stamp=price=value=None
        if r['pending']:
            reason='成交待核对'
        elif not r['shares']:
            reason='缺份额'
        elif code in MONEY or '货币' in r['name']:
            reason='货基收益待确认'
        else:
            try:
                day,px=quote(code,r['share_class']=='场内')
                if day>today or not px.is_finite() or px<=0 or (r['nav_day'] and day.isoformat()<r['nav_day']):
                    raise ValueError("invalid price")
                stamp=day.isoformat()
                price=str(px)
                value=int((Decimal(r['shares'])*px*100).quantize(Decimal('1'),rounding=ROUND_HALF_UP))
                reason='按原份额估算'
            except (OSError,ValueError,KeyError,IndexError,TypeError,ArithmeticError) as exc:
                print("quote failed",type(exc).__name__,file=sys.stderr)
                failures+=1
                reason='行情不可用'
        marks.append((today.isoformat(),r['pool'],r['sub'],code,r['share_class'],r['day'],stamp,price,value,reason))
    with db:
        db.execute('BEGIN IMMEDIATE')
        if rows!=[dict(r) for r in db.execute(inputs)]:
            raise RuntimeError("ledger changed during update")
        db.execute("DELETE FROM daily_marks WHERE run_day=?",(today.isoformat(),))
        db.executemany("INSERT INTO daily_marks VALUES(?,?,?,?,?,?,?,?,?,?)",marks)
    print(today,"rows",len(rows),"estimated",sum(m[8] is not None for m in marks),"failed",failures)
    return failures


if __name__=='__main__':
    os.umask(0o077)
    with sqlite3.connect('file:data/portfolio.db?mode=rw',uri=True) as db:
        sys.exit(int(bool(update(db,dt.datetime.now(ZoneInfo("Asia/Shanghai")).date()))))
