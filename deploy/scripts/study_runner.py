"""This source is appended to a generated signal function and runs ONLY inside quant-sandbox."""
import os, json, bisect, math, hashlib
from pathlib import Path
import pandas as pd

def mean(xs, n):
    return sum(xs[-n:])/len(xs[-n:]) if not n or len(xs)>=n else float('nan')

def peak(xs, n):
    return max(xs[-n:]) if not n or len(xs)>=n else float('nan')

def low(xs, n):
    return min(xs[-n:]) if not n or len(xs)>=n else float('nan')

def lag(xs, n):
    return xs[-1-n] if len(xs)>n else float('nan')

def simulate(p):
    root=Path(os.environ['QUANT_DATA_DIR'])
    base=root/'etf'/p['ticker']
    market=pd.read_parquet(base.with_suffix('.parquet')).sort_values('date').set_index('date')
    market.index=pd.to_datetime(market.index)
    if not market.index.is_unique:
        raise ValueError("duplicate sessions")
    splits={pd.Timestamp(day):float(split) for day,_,split,_ in json.loads(base.with_suffix('.factors').read_text())}
    factors=[max((v for d,v in splits.items() if d<=t), default=1.0) for t in market.index]
    if p['lag']:
        nav=pd.read_parquet(root/'fund'/(p['ticker'][2:]+'.parquet')).set_index('date')
        nav.index=pd.to_datetime(nav.index)
    if p['series']:
        path=Path('/var/lib/quant-public-series')/(p['sha']+'.csv')
        assert hashlib.sha256(path.read_bytes()).hexdigest()==p['sha']
        frame=pd.read_csv(path,na_values=['.']).dropna()
        dates=pd.to_datetime(frame.iloc[:,0]).tolist()
        points=frame.iloc[:,1].astype(float).tolist()
    sessions=market.index
    end=min(sessions[-1],pd.Timestamp(p['end'])) if p['end'] else sessions[-1]
    start=pd.Timestamp(p['start']) if p['start'] else end-pd.DateOffset(years=p['years'])+pd.Timedelta(days=1)
    if start<sessions[0]-pd.Timedelta(days=7) or end>sessions[-1] or start>=end:
        raise ValueError("requested date range not covered")
    if p['end'] and (pd.Timestamp(p['end'])-end).days>5:
        raise ValueError("requested end not covered")
    valid=(market.volume>0)&(market.open>0)&(market.close>0)
    close=market.close.tolist()
    orders=[]; missing=0; last=-10**7; history=[]; eligible=0
    for i,t in enumerate(sessions):
        if t>end: break
        if not valid.iloc[i]: continue
        price=close[i]
        history.append(price*factors[i])
        if t<start or i+1>=len(sessions) or sessions[i+1]>end: continue
        j=i+1
        while j<len(sessions) and not valid.iloc[j]: j+=1
        if j>=len(sessions) or sessions[j]>end: continue
        ref=[]; unit=None; stamps=[]
        if p['series']:
            # The US close on the same calendar day is still in the future at China close.
            k=bisect.bisect_left(dates,t)
            if not k or (t-dates[k-1]).days>6: missing+=1; continue
            ref=points[:k]; stamps.append('指数'+str(dates[k-1].date()))
        if p['lag']:
            if i<p["lag"]: missing+=1; continue
            nd=sessions[i-p['lag']]
            if nd not in nav.index: missing+=1; continue
            unit=float(nav.at[nd,'unit'])
            if not math.isfinite(unit) or unit<=0: missing+=1; continue
            # Fund and exchange splits can become effective on different days.
            if any(v!=1 and nd-pd.Timedelta(days=3)<=d<=t+pd.Timedelta(days=3) for d,v in splits.items()):
                missing+=1; continue
            stamps.append('净值'+str(nd.date()))
        eligible+=1
        if i-last<p['cooldown']: continue
        metrics,buy=signal(history,ref,price,unit,p['window'])
        if not all(math.isfinite(v) for v in metrics.values()): continue
        if type(buy).__name__ not in ('bool','bool_'): raise ValueError('expected boolean signal')
        if not buy: continue
        last=i
        orders.append([str(t.date()),str(sessions[j].date()),{k:round(v,6) for k,v in metrics.items()},' '.join(stamps)])
        if len(orders)>=p['parts']: break
    if not eligible: raise ValueError("no aligned observations")
    return dict(start=str(sessions[sessions>=start][0].date()),end=str(sessions[sessions<=end][-1].date()),orders=orders,skipped=missing)

if __name__=='__main__':
    print(json.dumps(simulate(config),ensure_ascii=False,allow_nan=False))
