"""Import complete platform snapshots from stdin. No account numbers or raw attachments."""
import datetime
import json
import os
import re
import sqlite3
import sys

POOLS = {"天天基金", "支付宝", "理财通", "东方财富", "券商二"}
SCHEMA = """
CREATE TABLE IF NOT EXISTS daily_positions(
 day TEXT NOT NULL, pool TEXT NOT NULL, sub TEXT NOT NULL, code TEXT NOT NULL,
 name TEXT NOT NULL, share_class TEXT NOT NULL, shares TEXT, nav TEXT, nav_day TEXT,
 value_cents INTEGER NOT NULL, profit_cents INTEGER, source TEXT NOT NULL,
 PRIMARY KEY(day,pool,sub,code,share_class));
CREATE VIEW IF NOT EXISTS latest_positions AS
 SELECT p.* FROM daily_positions p JOIN
 (SELECT pool,max(day) day FROM daily_positions GROUP BY pool) USING(pool,day);
CREATE TABLE IF NOT EXISTS daily_operations(
 day TEXT NOT NULL, pool TEXT NOT NULL, code TEXT NOT NULL, side TEXT NOT NULL,
 shares TEXT NOT NULL, amount_cents INTEGER NOT NULL, ref TEXT NOT NULL,
 source TEXT NOT NULL, PRIMARY KEY(pool,day,ref));
"""


def ingest(db, rows):
    if not rows:
        raise ValueError("empty import")
    groups = {}
    for row in rows:
        day,pool,sub,code,name,kind,shares,nav,nav_day,value,profit,source = row
        if (datetime.date.fromisoformat(day).isoformat()!=day or pool not in POOLS
                or not re.fullmatch('[0-9]{6}',code) or type(value)!=int or value<0
                or (profit is not None and type(profit)!=int)
                or not all(isinstance(v,str) and re.fullmatch(r'[\w（）()·. +\-]{1,100}',v)
                           for v in (sub,name,kind,source))):
            raise ValueError("invalid position")
        if nav_day and datetime.date.fromisoformat(nav_day)>datetime.date.fromisoformat(day):
            raise ValueError("future NAV")
        for v in (shares,nav):
            if v is not None and not re.fullmatch(r'[0-9]{1,14}(?:\.[0-9]{1,10})?',v):
                raise ValueError("invalid shares or NAV")
        groups.setdefault((day,pool),[]).append(tuple(row))
    db.executescript(SCHEMA)
    with db:
        db.execute("BEGIN IMMEDIATE")
        for key, batch in groups.items():
            old=db.execute("SELECT * FROM daily_positions WHERE day=? AND pool=?",key).fetchall()
            if old:
                if len(old)!=len(batch) or set(old)!=set(batch):
                    raise ValueError("conflicting platform snapshot")
                continue
            db.executemany("INSERT INTO daily_positions VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",batch)


if __name__ == "__main__":
    os.umask(0o077)
    with sqlite3.connect(sys.argv[1]) as conn:
        ingest(conn,json.load(sys.stdin))
        for table in ("daily_positions","latest_positions","daily_operations"):
            print(table,conn.execute("SELECT count(*) FROM "+table).fetchone()[0])
