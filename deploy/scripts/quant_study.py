"""Public strategy compiler. Never execute model code in this process."""
import ast
import csv
import hashlib
import io
import itertools
import keyword
import json
import math
import os
import re
import socket
import sys
import tempfile
import urllib.request
from datetime import date
from pathlib import Path

PUBLIC = Path('/var/lib/quant-public-series')
MARKET = Path('/data/quant-history15/etf')
PROMPT = """把公开 ETF 买入研究请求编译成严格 JSON，不输出分析。只支持收盘信号、下一可交易开盘买入、固定预算分份、持有至期末，不支持卖出再买、杠杆、外部资金流。无法准确表达则只返回 {"unsupported":"原因"}。不要更换标的、用代理或推测结果。
字段必须包含 symbols(用户指定的全部6位ETF代码字符串列表), series(外部日收盘指数对应的 FRED series ID，没有则空字符串；如纳斯达克100=NASDAQ100，标普500=SP500), windows(用户指定的窗口列表，历史高点用0，没有窗口用[0]，若有“或”两种均保留), parts(仓位等份数列表，单笔满仓1，等额未指定默认5，若提及两种都保留), cooldown(相隔交易日数，默认1), capital(初始模拟元默认10000), years(近几年默认5), start,end(只有明确回测日期才填ISO日期，否则均为空字符串), nav_lag(若需T-N基金单位净值则填N，否则0), factors(1至4个英文小写变量名到Python数学表达式的对象), buy(引用因子变量的Python布尔表达式)。
写Python表达式，不写函数定义。可用变量 price 为ETF原始收盘价，nav为已滞后净值，prices为含当日的拆分调整收盘历史，index为严格早于当日的外部收盘历史，window为当前窗口整数。仅允许四个函数 peak(序列,窗口)、low(序列,窗口)、mean(序列,窗口)、lag(序列,N)，lag(index,0)表示最新已知外部指数收盘。允许加减乘除、括号、比较和and/or。禁止索引下标、赋值、导入。百分比因子值以百分点计，回撤命名drawdown_pct，溢价命名premium_pct。所有策略条件都由你写成表达式，不要把仓位和冷却写进buy。市场参考不是回测条件。"""
FUNCS={'peak','low','mean','lag'}

def check_expr(expr, names):
    if not isinstance(expr,str) or len(expr)>280:
        raise ValueError('表达式过长')
    tree=ast.parse(expr,mode='eval')
    for node in ast.walk(tree):
        if not isinstance(node,(ast.Expression,ast.Name,ast.Load,ast.Constant,ast.Call,ast.BinOp,
                    ast.Add,ast.Sub,ast.Mult,ast.Div,ast.UnaryOp,ast.USub,ast.UAdd,
                    ast.Compare,ast.Lt,ast.LtE,ast.Gt,ast.GtE,ast.Eq,ast.NotEq,ast.BoolOp,ast.And,ast.Or)):
            raise ValueError('不支持的表达式类型 '+type(node).__name__)
        if isinstance(node,ast.Name) and node.id not in names|FUNCS:
            raise ValueError('未知变量 '+node.id)
        if isinstance(node,ast.Constant) and (type(node.value) not in (int,float) or abs(node.value)>1e8):
            raise ValueError('非法常量')
        if isinstance(node,ast.Call):
            if not isinstance(node.func,ast.Name) or node.func.id not in FUNCS or len(node.args)!=2 or node.keywords:
                raise ValueError('函数只能使用序列和窗口')
            xs,n=node.args
            if not isinstance(xs,ast.Name) or xs.id not in {'index','prices'} or not (
                isinstance(n,ast.Name) and n.id=='window' or isinstance(n,ast.Constant) and type(n.value)==int and n.value>=0):
                raise ValueError('窗口参数无效')
    return ast.unparse(tree)

def compile_signal(plan):
    names={'prices','price','window'}
    if plan['series']: names.add('index')
    if plan['nav_lag']: names.add('nav')
    fields=plan['factors']
    if not isinstance(fields,dict) or not 1<=len(fields)<=4: raise ValueError('因子定义不完整')
    lines=['def signal(prices,index,price,nav,window):']
    for key,expr in fields.items():
        if keyword.iskeyword(key) or not re.fullmatch('[a-z][a-z_0-9]{0,28}',key) or key in names|FUNCS|{'nav','index'}:
            raise ValueError('因子名无效')
        lines.append('    '+key+' = '+check_expr(expr,names))
        names.add(key)
    if plan['series'] and not any(re.search(r'\bindex\b',expr) for expr in fields.values()):
        raise ValueError('外部序列未使用')
    if plan['nav_lag'] and not any(re.search(r'\bnav\b',expr) for expr in fields.values()):
        raise ValueError('净值未使用')
    buy=check_expr(plan['buy'],set(fields))
    if not all(re.search(r'\b'+k+r'\b',buy) for k in fields):
        raise ValueError('因子未进入买入条件')
    if not isinstance(ast.parse(buy,mode='eval').body,(ast.Compare,ast.BoolOp)):
        raise ValueError('必须有买入比较条件')
    lines.append('    return {'+', '.join(repr(k)+': '+k for k in fields)+'}, '+buy)
    source='\n'.join(lines)+'\n'
    ast.parse(source)
    return source

def variants(plan):
    dims=[]
    for key,minval,maxval in [('windows',0,10000),('parts',1,40)]:
        seq=plan[key]
        if not isinstance(seq,list) or not seq or any(type(n)!=int or not minval<=n<=maxval for n in seq):
            raise ValueError(key+' 参数无效')
        dims.append(list(dict.fromkeys(seq)))
    for key,lo,hi in [('cooldown',0,3000),('nav_lag',0,20),('capital',100,10**7),('years',1,30)]:
        if type(plan[key])!=int or not lo<=plan[key]<=hi: raise ValueError(key+' 参数无效')
    for k in ['start','end']:
        if plan[k]: date.fromisoformat(plan[k])
    if not re.fullmatch('[A-Z0-9_]{0,32}',plan['series']): raise ValueError('无效外部序列')
    symbols=plan['symbols']
    if not isinstance(symbols,list) or not 1<=len(symbols)<=4: raise ValueError('标的数量无效')
    tickers=[]
    for sym in dict.fromkeys(symbols):
        if not re.fullmatch('[0-9]{6}',sym): raise ValueError('标的无效')
        paths=[p for p in MARKET.glob('??'+sym+'.parquet') if re.fullmatch('(sh|sz)'+sym,p.stem)]
        if len(paths)!=1: raise ValueError('缺少场内行情 '+sym)
        tickers.append(paths[0].stem)
    combinations=list(itertools.product(tickers,*dims))
    if len(combinations)>12: raise ValueError('单次最多12组')
    return combinations

def fetch_series(series):
    if not series: return ''
    url='https://fred.stlouisfed.org/graph/fredgraph.csv?id='+series
    with urllib.request.urlopen(url,timeout=22) as response:
        blob=response.read(2000001)
    if len(blob)>2000000: raise ValueError('序列超过大小限制')
    rows=csv.reader(io.StringIO(blob.decode('utf-8-sig')))
    if next(rows,None)!=['observation_date',series]: raise ValueError('FRED 数据表头不符')
    last=date.min
    for day,value in rows:
        d=date.fromisoformat(day)
        if d<=last or value not in ('','.') and not math.isfinite(float(value)):
            raise ValueError('FRED 时间序列无效')
        last=d
    if last==date.min: raise ValueError('FRED 无数据')
    digest=hashlib.sha256(blob).hexdigest()
    with tempfile.NamedTemporaryFile(dir=PUBLIC,delete=False) as f:
        f.write(blob)
        os.fchmod(f.fileno(),0o644)
    os.replace(f.name,PUBLIC/(digest+'.csv'))
    return digest

def call(kind,payload):
    with socket.socket(socket.AF_UNIX) as conn:
        conn.settimeout(40)
        conn.connect('/run/quant-'+kind+'.sock')
        conn.sendall(json.dumps(payload,ensure_ascii=False).encode()+b'\n')
        conn.shutdown(socket.SHUT_WR)
        result=json.load(conn.makefile())
    if not result.get('ok') or result.get('truncated'):
        raise ValueError(kind+' '+str(result.get('error') or result.get('stderr') or '返回被截断')[-220:])
    return result

def run_case(plan,source,sha,ticker,window,parts,delay,model):
    cfg=dict(ticker=ticker,series=plan['series'],sha=sha,window=window,parts=parts,lag=delay,
             cooldown=plan['cooldown'],start=plan['start'],end=plan['end'],years=plan['years'])
    code=source+'config = '+repr(cfg)+'\n'+Path(__file__).with_name('study_runner.py').read_text().rstrip()
    run=call('sandbox',dict(code=code,timeout_sec=25))
    data=json.loads(run['stdout'])
    orders=[]
    for day,fill,metrics,note in data['orders']:
        orders.append(dict(signal_date=day,date=fill,action='BUY',price_type='open',
            amount=plan['capital']/parts,drawdown_pct=metrics.get('drawdown_pct'),premium_pct=metrics.get('premium_pct'),
            note=note+' '+json.dumps(metrics)))
    name=f"{ticker[2:]} · 窗口{window or '全历史'} · {parts}份"+(f" · T-{delay}" if delay else '')
    logic=json.dumps(plan['factors'],ensure_ascii=False)+' 买入 '+plan['buy']
    risk='无净值披露时间，T-N为假设，不保证当时可见。' if delay else '按日线模拟并保留信号时点。'
    payload=dict(strategy_id='study_'+ticker,name=name,version='v1',result_kind='reproducible_study',
        source='MiniHarness 自主研究',symbol=ticker[2:],start=data['start'],end=data['end'],capital=plan['capital'],
        hypothesis=logic,logic=logic,rules={'kind':'generated_python','buy':plan['buy'],'factors':plan['factors']},params=cfg,
        code=code,sandbox_code_sha256=run['code_sha256'],trade_events=orders,
        data_source='quant-history15'+(' + FRED '+plan['series'] if sha else ''),
        data_gaps=risk,ai_summary=f"次日可交易开盘执行，冷却{plan['cooldown']}日，候选{len(orders)}次，扫描中跳过{data['skipped']}个对齐缺口或拆分邻近日。",
        risk_warnings='研究试算，不参与排名。'+risk,model=model)
    payload['request_id']='study-v6-'+hashlib.sha256(json.dumps(payload,sort_keys=True).encode()).hexdigest()[:40]
    result=call('research-save',payload)
    if result['scorable'] or result['alert_authorized']: raise ValueError('研究隔离失败')
    return dict(name=name,id=result['run_id'],strategy=result['strategy'],hold=result['hold'],start=data['start'],end=data['end'])

def study(text):
    sys.path.insert(0,'/opt/quantlab/research-v1')
    from research.chat_agent import load_config,call_llm,strip_fence
    if not isinstance(text,str) or not 3<=len(text)<=3000 or re.search(r'账户余额|持仓截图|银行卡|身份证|密钥|密码|1[3-9]\d{9}',text):
        raise ValueError('请仅发脱敏公开策略，最多3000字')
    messages=[dict(role='system',content=PROMPT),dict(role='user',content=text)]
    cfg=load_config("STUDY")
    for attempt in range(2):
        raw=call_llm(messages,cfg,temperature=0,max_tokens=7500)
        try:
            plan=json.loads(strip_fence(raw))
            if not isinstance(plan,dict): raise ValueError('必须返回对象')
            if plan.get('unsupported'): raise RuntimeError('无法完整表达：'+str(plan['unsupported'])[:150])
            cases=variants(plan)
            if any(sym not in text for sym in plan['symbols']): raise ValueError('只允许原文中明确给出的ETF代码')
            source=compile_signal(plan)
            break
        except (ValueError,KeyError,TypeError,SyntaxError) as e:
            if attempt: raise
            messages.extend([dict(role='assistant',content=raw),dict(role='user',content='修复代码/参数错误，不可改变原意：'+str(e)[:160])])
    sha=fetch_series(plan['series'])
    rows=[]
    for ticker,window,parts in cases:
        rows.append(run_case(plan,source,sha,ticker,window,parts,plan['nav_lag'],cfg['model']))
    return dict(ok=True,model=cfg['model'],plan=plan,source=source,sha=sha,results=rows)

if __name__=='__main__':
    try:
        result=study(json.load(sys.stdin)['idea'])
    except Exception as exc:
        result=dict(ok=False,error=type(exc).__name__+' '+str(exc)[:240])
    print(json.dumps(result,ensure_ascii=False,allow_nan=False))
