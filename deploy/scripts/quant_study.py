"""Public strategy compiler. Never execute model code in this process."""
import ast
from contextlib import contextmanager
import csv
import errno
import fcntl
import hashlib
import http.client
import io
import itertools
import json
import keyword
import math
import os
import re
import secrets
import socket
import stat
import sys
import tempfile
import urllib.error
import urllib.request
from datetime import date
from pathlib import Path

PUBLIC = Path('/var/lib/quant-public-series')
MARKET = Path('/data/quant-history15/etf')
DEFAULT_STATE_DIR = Path('/var/lib/quant-study-jobs/jobs')
STATE_DIR = Path(os.environ.get('QUANT_STUDY_STATE_DIR') or str(DEFAULT_STATE_DIR))
_INITIAL_STATE_DIR = STATE_DIR
CHECKPOINT_VERSION = 1
MAX_REQUEST_BYTES = 64 * 1024
MAX_CHECKPOINT_BYTES = 2 * 1024 * 1024

JOB_ID_RE = re.compile(r'[0-9a-f]{32}', re.ASCII)
SHA256_RE = re.compile(r'[0-9a-f]{64}', re.ASCII)
MODEL_ID_RE = re.compile(r'[A-Za-z0-9][A-Za-z0-9._:/@+ -]{0,79}', re.ASCII)
CHECKPOINT_KEYS = {
    'version', 'job_id', 'request_sha256', 'data_version',
    'model', 'plan', 'sha', 'series_file_present', 'results',
}
RESULT_ROW_KEYS = {'name', 'id', 'strategy', 'hold', 'start', 'end'}

TRANSIENT_ERRNOS = {
    errno.EAGAIN, errno.EWOULDBLOCK, errno.EINTR, errno.ETIMEDOUT,
    errno.ECONNREFUSED, errno.ECONNRESET, errno.ECONNABORTED,
    errno.EPIPE, errno.ENETUNREACH, errno.EHOSTUNREACH, errno.EBUSY,
}
TRANSIENT_MSG_RE = re.compile(
    r'(?:timed?\s*out|timeout|rate[\s_-]*limit|too many requests|'
    r'temporarily unavailable|service unavailable|bad gateway|gateway timeout|'
    r'connection (?:reset|refused|aborted|closed)|remote end closed|'
    r'internal server error|database is (?:locked|busy)|try again|'
    r'正在并发处理中|等待完成超时|超时|限流|暂时不可用|繁忙|'
    r'(?:http(?:\s+error)?|status(?:_code)?|code|error)[\s:=/-]*(?:408|429|500|502|503|504)\b)',
    re.IGNORECASE,
)
PERMANENT_MSG_RE = re.compile(
    r'(?:(?:http(?:\s+error)?|status(?:_code)?|code|error)[\s:=/-]*(?:400|401|403|404|422)\b|'
    r'unauthorized|forbidden|not found|invalid api key|missing api key|request_id=.*冲突)',
    re.IGNORECASE,
)
SECRET_ENV_KEY_RE = re.compile(r'(?:KEY|TOKEN|SECRET|PASS|AUTH|CRED)', re.IGNORECASE)
SECRET_VALUE_RE = re.compile(
    r'(?:-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*|'
    r'Bearer\s+\S+|'
    r'(?:oc_sk_|sk-|gsk_|xox[baprs]-|gh[pousr]_)[A-Za-z0-9._-]{6,})',
    re.IGNORECASE,
)
SECRET_KV_RE = re.compile(
    r"""((?:api[_-]?key|access[_-]?token|auth[_-]?token|token|secret|password|authorization)["']?\s*[:=]\s*["']?)([^\s,;'"}\]]+)""",
    re.IGNORECASE,
)
SECRET_URL_CRED_RE = re.compile(r'(https?://)[^/\s:@]+:[^/\s@]+@', re.IGNORECASE)
SECRET_QUERY_RE = re.compile(r'([?&](?:api[_-]?key|key|token|secret|password)=)[^&\s]+', re.IGNORECASE)
PRIVATE_PATH_RE = re.compile(
    r'(?:/etc/quantlab\S*|/var/lib/quant-study-jobs\S*|/run/credentials\S*|/etc/credstore\S*)'
)

PROMPT = """把公开 ETF 买入研究请求编译成严格 JSON，不输出分析。只支持收盘信号、下一可交易开盘买入、固定预算分份、持有至期末，不支持卖出再买、杠杆、外部资金流。无法准确表达则只返回 {"unsupported":"原因"}。不要更换标的、用代理或推测结果。
字段必须包含 symbols(用户指定的全部6位ETF代码字符串列表), series(外部日收盘指数对应的 FRED series ID，没有则空字符串；如纳斯达克100=NASDAQ100，标普500=SP500), windows(用户指定的窗口列表，历史高点用0，没有窗口用[0]，若有“或”两种均保留), parts(仓位等份数列表，单笔满仓1，等额未指定默认5，若提及两种都保留), cooldown(相隔交易日数，默认1), capital(初始模拟元默认10000), years(近几年默认5), start,end(只有明确回测日期才填ISO日期，否则均为空字符串), nav_lag(若需T-N基金单位净值则填N，否则0), factors(1至4个英文小写变量名到Python数学表达式的对象), buy(引用因子变量的Python布尔表达式)。
写Python表达式，不写函数定义。可用变量 price 为ETF原始收盘价，nav为已滞后净值，prices为含当日的拆分调整收盘历史，index为严格早于当日的外部收盘历史，window为当前窗口整数。仅允许四个函数 peak(序列,窗口)、low(序列,窗口)、mean(序列,窗口)、lag(序列,N)，lag(index,0)表示最新已知外部指数收盘。允许加减乘除、括号、比较和and/or。禁止索引下标、赋值、导入。百分比因子值以百分点计，回撤命名drawdown_pct，溢价命名premium_pct。所有策略条件都由你写成表达式，不要把仓位和冷却写进buy。市场参考不是回测条件。"""
FUNCS={'peak','low','mean','lag'}


class StudyError(Exception):
    def __init__(self, message, *, retryable):
        super().__init__(message)
        self.retryable = bool(retryable)


class PermanentStudyError(StudyError, ValueError):
    def __init__(self, message):
        StudyError.__init__(self, message, retryable=False)


class UnsupportedStudyError(StudyError, RuntimeError):
    def __init__(self, message):
        StudyError.__init__(self, message, retryable=False)


class RetryableStudyError(StudyError, RuntimeError):
    def __init__(self, message):
        StudyError.__init__(self, message, retryable=True)


def is_retryable_error(exc):
    if isinstance(exc, StudyError):
        return exc.retryable
    if isinstance(exc, urllib.error.HTTPError):
        return exc.code in (408, 429) or 500 <= exc.code < 600
    if isinstance(exc, (TimeoutError, socket.timeout, ConnectionError, urllib.error.URLError, http.client.HTTPException)):
        return True
    if isinstance(exc, OSError):
        return exc.errno in TRANSIENT_ERRNOS
    if isinstance(exc, (ValueError, KeyError, TypeError, SyntaxError, LookupError, ArithmeticError)):
        return False
    status = getattr(exc, 'status_code', None)
    if not isinstance(status, int):
        status = getattr(exc, 'status', None)
    if isinstance(status, int):
        return status in (408, 429) or 500 <= status < 600
    cls_name = type(exc).__name__.lower()
    if any(tok in cls_name for tok in (
        'timeout', 'connection', 'ratelimit', 'toomanyrequests',
        'serviceunavailable', 'internalserver', 'badgateway',
        'gatewaytimeout', 'temporary', 'transient',
    )):
        return True
    msg = str(exc)
    if PERMANENT_MSG_RE.search(msg):
        return False
    if TRANSIENT_MSG_RE.search(msg):
        return True
    return False


def _get_state_dir():
    if STATE_DIR != _INITIAL_STATE_DIR:
        return Path(STATE_DIR)
    env_dir = os.environ.get('QUANT_STUDY_STATE_DIR')
    if env_dir:
        return Path(env_dir)
    return Path(STATE_DIR)


def sanitize_error(text):
    s = re.sub(r'\s+', ' ', str(text)).strip()
    for env_k, env_v in os.environ.items():
        if env_v and len(env_v) >= 6 and SECRET_ENV_KEY_RE.search(env_k):
            if env_v in s:
                s = s.replace(env_v, '[REDACTED]')
    s = SECRET_VALUE_RE.sub('[REDACTED]', s)
    s = SECRET_KV_RE.sub(r'\1[REDACTED]', s)
    s = SECRET_URL_CRED_RE.sub(r'\1[REDACTED]@', s)
    s = SECRET_QUERY_RE.sub(r'\1[REDACTED]', s)
    s = PRIVATE_PATH_RE.sub('[PATH]', s)
    state_dir_str = str(_get_state_dir())
    if state_dir_str and len(state_dir_str) > 1 and state_dir_str in s:
        s = s.replace(state_dir_str, '[PATH]')
    return s[:240]


def format_error(exc):
    detail = str(exc).strip()
    raw = f'{type(exc).__name__} {detail}' if detail else type(exc).__name__
    return dict(ok=False, error=sanitize_error(raw), retryable=bool(is_retryable_error(exc)))


def validate_job_id(job_id):
    if job_id is None:
        return None
    if not isinstance(job_id, str) or not JOB_ID_RE.fullmatch(job_id):
        raise PermanentStudyError('job_id 必须为32位小写十六进制')
    return job_id


def validate_model_id(model):
    if (not isinstance(model, str) or model != model.strip()
            or not MODEL_ID_RE.fullmatch(model) or SECRET_VALUE_RE.search(model)):
        raise PermanentStudyError('模型标识无效')
    return model


def _sha256_file(path):
    h = hashlib.sha256()
    with path.open('rb') as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _sha256_text(text):
    return hashlib.sha256(text.encode('utf-8')).hexdigest()


def variant_name(ticker, window, parts, delay):
    return f"{ticker[2:]} · 窗口{window or '全历史'} · {parts}份"+(f" · T-{delay}" if delay else '')


def variant_key(ticker, window, parts, delay):
    return f'{ticker}:{window}:{parts}:{delay}'


def variant_request_id(job_id, ticker, window, parts, delay):
    tag = hashlib.sha256(variant_key(ticker, window, parts, delay).encode('utf-8')).hexdigest()[:24]
    return f'study-job-{job_id}-{tag}'


def compute_data_version(tickers, nav_lag):
    runner_path = Path(__file__).with_name('study_runner.py')
    market_info = {}
    for ticker in sorted(set(tickers)):
        pq_path = MARKET / f'{ticker}.parquet'
        fac_path = MARKET / f'{ticker}.factors'
        entry = {
            'parquet': _sha256_file(pq_path),
            'factors': _sha256_file(fac_path) if fac_path.is_file() else 'missing',
        }
        if nav_lag:
            fund_path = MARKET.parent / 'fund' / f'{ticker[2:]}.parquet'
            entry['fund'] = _sha256_file(fund_path) if fund_path.is_file() else 'unavailable'
        market_info[ticker] = entry
    payload = {
        'runner_sha256': _sha256_file(runner_path),
        'market': market_info,
    }
    return _sha256_text(json.dumps(payload, sort_keys=True, separators=(',', ':')))


def _ensure_private_state_dir():
    state_dir = _get_state_dir()
    if state_dir.is_symlink():
        raise PermanentStudyError('状态目录不能为符号链接')
    resolved = state_dir.resolve()
    for forbidden in (PUBLIC.resolve(), MARKET.resolve()):
        if resolved == forbidden or forbidden in resolved.parents or resolved in forbidden.parents:
            raise PermanentStudyError('状态目录必须与公开或行情目录隔离')
    state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    if state_dir.is_symlink() or not state_dir.is_dir():
        raise PermanentStudyError('状态目录无效')
    os.chmod(state_dir, 0o700)
    st = state_dir.stat()
    if hasattr(os, 'geteuid') and st.st_uid != os.geteuid():
        raise PermanentStudyError('状态目录属主异常')
    if stat.S_IMODE(st.st_mode) & 0o077 != 0:
        raise PermanentStudyError('状态目录权限不安全')
    return state_dir


@contextmanager
def job_lock(state_dir, job_id):
    lock_path = state_dir / f'{job_id}.lock'
    flags = os.O_CREAT | os.O_RDWR | os.O_CLOEXEC | getattr(os, 'O_NOFOLLOW', 0)
    try:
        fd = os.open(str(lock_path), flags, 0o600)
    except OSError as exc:
        if exc.errno == errno.ELOOP:
            raise PermanentStudyError('锁文件非法') from exc
        raise
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise PermanentStudyError('锁文件类型非法')
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            if exc.errno in (errno.EAGAIN, errno.EWOULDBLOCK, errno.EACCES):
                raise RetryableStudyError('同 job_id 任务正在执行中，请稍后重试') from exc
            raise
        os.fchmod(fd, 0o600)
        try:
            yield
        finally:
            try:
                fcntl.flock(fd, fcntl.LOCK_UN)
            except OSError:
                pass
    finally:
        os.close(fd)


def _fsync_dir(directory):
    flags = os.O_RDONLY | getattr(os, 'O_DIRECTORY', 0) | os.O_CLOEXEC
    try:
        dir_fd = os.open(str(directory), flags)
    except OSError:
        return
    try:
        os.fsync(dir_fd)
    except OSError as exc:
        if exc.errno != errno.EINVAL:
            raise
    finally:
        os.close(dir_fd)


def write_checkpoint_atomic(path, state):
    data = (json.dumps(state, ensure_ascii=False, sort_keys=True, separators=(',', ':'), allow_nan=False) + '\n').encode('utf-8')
    tmp = path.parent / f'.{path.name}.{os.getpid()}.{secrets.token_hex(6)}.tmp'
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_CLOEXEC | getattr(os, 'O_NOFOLLOW', 0)
    fd = os.open(str(tmp), flags, 0o600)
    try:
        view = memoryview(data)
        written = 0
        while written < len(data):
            written += os.write(fd, view[written:])
        os.fsync(fd)
    except Exception:
        os.close(fd)
        try:
            os.unlink(str(tmp))
        except OSError:
            pass
        raise
    os.close(fd)
    try:
        os.replace(str(tmp), str(path))
        _fsync_dir(path.parent)
    except Exception:
        try:
            os.unlink(str(tmp))
        except OSError:
            pass
        raise


def read_checkpoint(path):
    flags = os.O_RDONLY | os.O_CLOEXEC | getattr(os, 'O_NOFOLLOW', 0)
    try:
        fd = os.open(str(path), flags)
    except FileNotFoundError:
        return None
    except OSError as exc:
        if exc.errno == errno.ELOOP:
            raise PermanentStudyError('断点文件非法') from exc
        raise
    try:
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            raise PermanentStudyError('断点文件类型非法')
        chunks = []
        total = 0
        while True:
            chunk = os.read(fd, 65536)
            if not chunk:
                break
            total += len(chunk)
            if total > MAX_CHECKPOINT_BYTES:
                raise PermanentStudyError('断点文件过大')
            chunks.append(chunk)
    finally:
        os.close(fd)
    try:
        state = json.loads(b''.join(chunks).decode('utf-8'))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PermanentStudyError('断点文件已损坏') from exc
    if not isinstance(state, dict):
        raise PermanentStudyError('断点格式无效')
    return state


def _make_checkpoint(job_id, request_sha256, data_version, model, plan, sha, series_file_present, results):
    return {
        'version': CHECKPOINT_VERSION,
        'job_id': job_id,
        'request_sha256': request_sha256,
        'data_version': data_version,
        'model': model,
        'plan': plan,
        'sha': sha,
        'series_file_present': bool(series_file_present),
        'results': results,
    }


def _validate_cached_row(row, expected_name):
    if not isinstance(row, dict) or set(row.keys()) != RESULT_ROW_KEYS:
        raise PermanentStudyError('断点变体结果结构无效')
    if row['name'] != expected_name:
        raise PermanentStudyError('断点变体名称不一致')
    if not isinstance(row['id'], str) or not 1 <= len(row['id']) <= 96:
        raise PermanentStudyError('断点变体记录ID无效')
    for k in ('start', 'end'):
        if not isinstance(row[k], str):
            raise PermanentStudyError('断点变体日期无效')
        try:
            date.fromisoformat(row[k])
        except ValueError as exc:
            raise PermanentStudyError('断点变体日期格式无效') from exc
    if not isinstance(row['strategy'], dict) or not isinstance(row['hold'], dict):
        raise PermanentStudyError('断点变体指标无效')
    if SECRET_VALUE_RE.search(json.dumps(row, ensure_ascii=False)):
        raise PermanentStudyError('断点变体结果包含非法内容')


def validate_checkpoint(state, *, job_id, text, request_sha256):
    if set(state.keys()) != CHECKPOINT_KEYS:
        raise PermanentStudyError('断点字段不完整或包含非法字段')
    if type(state['version']) is not int or state['version'] != CHECKPOINT_VERSION:
        raise PermanentStudyError('断点版本不受支持')
    if state['job_id'] != job_id:
        raise PermanentStudyError('断点 job_id 不匹配')
    if state['request_sha256'] != request_sha256:
        raise PermanentStudyError('同 job_id 请求摘要不一致')
    model = validate_model_id(state['model'])
    plan = state['plan']
    if not isinstance(plan, dict) or plan.get('unsupported'):
        raise PermanentStudyError('断点计划无效')
    try:
        cases = variants(plan)
        if any(sym not in text for sym in plan['symbols']):
            raise PermanentStudyError('只允许原文中明确给出的ETF代码')
        source = compile_signal(plan)
    except PermanentStudyError:
        raise
    except (ValueError, KeyError, TypeError, SyntaxError) as exc:
        raise PermanentStudyError('断点计划校验失败: ' + str(exc)) from exc
    current_data_version = compute_data_version([t for t, _, _ in cases], plan['nav_lag'])
    if not isinstance(state['data_version'], str) or state['data_version'] != current_data_version:
        raise PermanentStudyError('数据版本已变化，拒绝续跑旧断点')
    series_file_present = state['series_file_present']
    if type(series_file_present) is not bool:
        raise PermanentStudyError('断点外部序列状态无效')
    results = state['results']
    if not isinstance(results, dict):
        raise PermanentStudyError('断点结果表无效')
    sha = state['sha']
    if sha is None:
        if results:
            raise PermanentStudyError('外部序列未就绪但存在已保存变体')
    elif plan['series']:
        if not isinstance(sha, str) or not SHA256_RE.fullmatch(sha):
            raise PermanentStudyError('断点外部序列摘要无效')
        series_path = PUBLIC / (sha + '.csv')
        if series_path.is_symlink():
            raise PermanentStudyError('外部序列文件非法')
        if series_path.exists():
            if not series_path.is_file() or _sha256_file(series_path) != sha:
                raise PermanentStudyError('外部序列数据版本不一致')
        elif series_file_present:
            raise PermanentStudyError('外部序列缓存文件缺失')
    else:
        if sha != '':
            raise PermanentStudyError('无外部序列时断点摘要必须为空')
    expected_names = {
        variant_key(t, w, p, plan['nav_lag']): variant_name(t, w, p, plan['nav_lag'])
        for t, w, p in cases
    }
    validated_results = {}
    for k, row in results.items():
        if k not in expected_names:
            raise PermanentStudyError('断点包含未知变体')
        _validate_cached_row(row, expected_names[k])
        validated_results[k] = row
    return plan, cases, source, model, current_data_version, sha, series_file_present, validated_results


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
        f.flush()
        os.fsync(f.fileno())
        os.fchmod(f.fileno(),0o644)
    os.replace(f.name,PUBLIC/(digest+'.csv'))
    return digest

def call(kind,payload):
    try:
        with socket.socket(socket.AF_UNIX) as conn:
            conn.settimeout(245 if kind == 'gemini' else 40)
            conn.connect('/run/quant-'+kind+'.sock')
            conn.sendall(json.dumps(payload,ensure_ascii=False).encode()+b'\n')
            conn.shutdown(socket.SHUT_WR)
            result=json.load(conn.makefile())
    except PermissionError as exc:
        raise PermanentStudyError(f'{kind} 权限不足') from exc
    except (TimeoutError, socket.timeout, ConnectionError, FileNotFoundError, OSError) as exc:
        if isinstance(exc, (TimeoutError, socket.timeout, ConnectionError, FileNotFoundError)) or exc.errno in TRANSIENT_ERRNOS:
            raise RetryableStudyError(f'{kind} 服务暂时不可用: {type(exc).__name__}') from exc
        raise PermanentStudyError(f'{kind} 通信错误: {type(exc).__name__}') from exc
    except (json.JSONDecodeError, UnicodeDecodeError) as exc:
        raise RetryableStudyError(f'{kind} 响应中断') from exc
    if not isinstance(result, dict):
        raise RetryableStudyError(kind + ' 响应格式异常')
    if result.get('truncated'):
        raise PermanentStudyError(kind + ' 返回被截断')
    if not result.get('ok'):
        detail = str(result.get('error') or result.get('stderr') or '执行失败')[-220:]
        if result.get('retryable') is True or (
            TRANSIENT_MSG_RE.search(detail) and not PERMANENT_MSG_RE.search(detail)
        ):
            raise RetryableStudyError(kind + ' ' + detail)
        raise PermanentStudyError(kind + ' ' + detail)
    return result

def run_case(plan,source,sha,ticker,window,parts,delay,model,job_id=None):
    job_id=validate_job_id(job_id)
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
    name=variant_name(ticker,window,parts,delay)
    logic=json.dumps(plan['factors'],ensure_ascii=False)+' 买入 '+plan['buy']
    risk='无净值披露时间，T-N为假设，不保证当时可见。' if delay else '按日线模拟并保留信号时点。'
    payload=dict(strategy_id='study_'+ticker,name=name,version='v1',result_kind='reproducible_study',
        source='MiniHarness 自主研究',symbol=ticker[2:],start=data['start'],end=data['end'],capital=plan['capital'],
        hypothesis=logic,logic=logic,rules={'kind':'generated_python','buy':plan['buy'],'factors':plan['factors']},params=cfg,
        code=code,sandbox_code_sha256=run['code_sha256'],trade_events=orders,
        data_source='quant-history15'+(' + FRED '+plan['series'] if sha else ''),
        data_gaps=risk,ai_summary=f"次日可交易开盘执行，冷却{plan['cooldown']}日，候选{len(orders)}次，扫描中跳过{data['skipped']}个对齐缺口或拆分邻近日。",
        risk_warnings='研究试算，不参与排名。'+risk,model=model)
    if job_id is not None:
        payload['request_id']=variant_request_id(job_id,ticker,window,parts,delay)
    else:
        payload['request_id']='study-v6-'+hashlib.sha256(json.dumps(payload,sort_keys=True).encode()).hexdigest()[:40]
    result=call('research-save',payload)
    if result['scorable'] or result['alert_authorized']: raise PermanentStudyError('研究隔离失败')
    return dict(name=name,id=result['run_id'],strategy=result['strategy'],hold=result['hold'],start=data['start'],end=data['end'])

def _plan_study(text):
    if '/opt/quantlab/research-v1' not in sys.path:
        sys.path.insert(0,'/opt/quantlab/research-v1')
    from research.chat_agent import load_config,call_llm,strip_fence
    messages=[dict(role='system',content=PROMPT),dict(role='user',content=text)]
    cfg = None
    model = None
    if os.environ.get('QUANT_GEMINI') == '1':
        try:
            gemini = call('gemini', {'prompt': PROMPT + '\n公开回测请求：' + text})
            raw = gemini['text']
            model = gemini['model']
        except RetryableStudyError:
            print('STUDY Gemini unavailable; switching to OpenCode Go', file=sys.stderr)
    for attempt in range(2):
        if attempt or model is None:
            if cfg is None:
                cfg = load_config('STUDY')
            raw = call_llm(messages,cfg,temperature=0,max_tokens=7500)
            model = cfg['model']
        try:
            plan=json.loads(strip_fence(raw))
            if not isinstance(plan,dict): raise ValueError('必须返回对象')
            if plan.get('unsupported'): raise UnsupportedStudyError('无法完整表达：'+str(plan['unsupported'])[:150])
            cases=variants(plan)
            if any(sym not in text for sym in plan['symbols']): raise ValueError('只允许原文中明确给出的ETF代码')
            source=compile_signal(plan)
            break
        except (ValueError,KeyError,TypeError,SyntaxError) as e:
            if attempt: raise
            messages.extend([dict(role='assistant',content=raw),dict(role='user',content='修复代码/参数错误，不可改变原意：'+str(e)[:160])])
    model=validate_model_id(model)
    return plan,cases,source,model

def study(text, job_id=None):
    if not isinstance(text,str) or not 3<=len(text)<=3000 or re.search(r'我的持仓|账户余额|持仓截图|持仓明细|资金账号|我的账户|个人账户|银行卡|身份证|密钥|密码|1[3-9]\d{9}',text):
        raise PermanentStudyError('请仅发脱敏公开策略，最多3000字')
    job_id=validate_job_id(job_id)
    if job_id is None:
        plan,cases,source,model=_plan_study(text)
        sha=fetch_series(plan['series'])
        rows=[]
        for ticker,window,parts in cases:
            rows.append(run_case(plan,source,sha,ticker,window,parts,plan['nav_lag'],model))
        return dict(ok=True,model=model,plan=plan,source=source,sha=sha,results=rows)

    state_dir=_ensure_private_state_dir()
    request_sha256=_sha256_text(text)
    with job_lock(state_dir,job_id):
        cp_path=state_dir/(job_id+'.json')
        raw_state=read_checkpoint(cp_path)
        if raw_state is not None:
            plan,cases,source,model,data_version,sha,series_file_present,saved_results=validate_checkpoint(
                raw_state,job_id=job_id,text=text,request_sha256=request_sha256
            )
        else:
            plan,cases,source,model=_plan_study(text)
            data_version=compute_data_version([t for t,_,_ in cases],plan['nav_lag'])
            sha='' if not plan['series'] else None
            series_file_present=False
            saved_results={}
            write_checkpoint_atomic(cp_path,_make_checkpoint(
                job_id,request_sha256,data_version,model,plan,sha,series_file_present,saved_results
            ))
        if sha is None:
            sha=fetch_series(plan['series'])
            if plan['series']:
                if not isinstance(sha,str) or not SHA256_RE.fullmatch(sha):
                    raise PermanentStudyError('外部序列摘要无效')
                series_path=PUBLIC/(sha+'.csv')
                series_file_present=series_path.is_file() and not series_path.is_symlink()
            else:
                sha=''
                series_file_present=False
            write_checkpoint_atomic(cp_path,_make_checkpoint(
                job_id,request_sha256,data_version,model,plan,sha,series_file_present,saved_results
            ))
        for ticker,window,parts in cases:
            vkey=variant_key(ticker,window,parts,plan['nav_lag'])
            if vkey not in saved_results:
                row=run_case(plan,source,sha,ticker,window,parts,plan['nav_lag'],model,job_id=job_id)
                saved_results[vkey]=row
                write_checkpoint_atomic(cp_path,_make_checkpoint(
                    job_id,request_sha256,data_version,model,plan,sha,series_file_present,saved_results
                ))
        rows=[saved_results[variant_key(t,w,p,plan['nav_lag'])] for t,w,p in cases]
        return dict(ok=True,model=model,plan=plan,source=source,sha=sha,results=rows)

def handle_request(req):
    try:
        if not isinstance(req, dict):
            raise PermanentStudyError('请求必须为 JSON 对象')
        if 'idea' not in req:
            raise PermanentStudyError('缺少 idea 参数')
        return study(req['idea'], job_id=req.get('job_id'))
    except Exception as exc:
        return format_error(exc)

def handle_raw_request(raw_bytes):
    try:
        if len(raw_bytes) > MAX_REQUEST_BYTES:
            raise PermanentStudyError('请求体过大')
        req = json.loads(raw_bytes.decode('utf-8'))
    except Exception as exc:
        if isinstance(exc, (UnicodeDecodeError, json.JSONDecodeError)):
            return format_error(PermanentStudyError('请求 JSON 无效'))
        return format_error(exc)
    return handle_request(req)

if __name__=='__main__':
    raw=sys.stdin.buffer.read(MAX_REQUEST_BYTES+1)
    result=handle_raw_request(raw)
    print(json.dumps(result,ensure_ascii=False,allow_nan=False))
