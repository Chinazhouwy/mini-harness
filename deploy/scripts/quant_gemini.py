"""One public planning request per socket. Keep OAuth and CLI output out of the bot."""
import json
import subprocess
import sys
import tempfile

MODEL = 'gemini-4-neon-xhigh'
DENY = [f'{action}(*)' for action in (
    'read_file', 'write_file', 'command', 'unsandboxed', 'read_url', 'execute_url', 'mcp'
)]


def plan(prompt):
    message = {'event': 'user', 'message': {'content': '禁止调用工具、读取文件和访问网络。' + prompt}}
    with tempfile.TemporaryDirectory() as work:
        p = subprocess.run([
            '/home/orca-dev/.local/bin/agy-cloud', '--sandbox', '--mode', 'plan',
            '--disable-slash-commands', '--model', MODEL, '--print-timeout', '230s',
            '--settings', json.dumps({'permissions': {'deny': DENY}}),
            '--input-format', 'stream-json', '--output-format', 'stream-json',
        ], input=json.dumps(message)+'\n', cwd=work, text=True, capture_output=True, timeout=235)
    if p.returncode == 0:
        for line in p.stdout.splitlines():
            event = json.loads(line)
            if event.get('event') == 'result':
                result = event['result']
                text = result.get('response', '').strip()
                if not result.get('error') and 0 < len(text) <= 16000:
                    return {'ok': True, 'model': MODEL, 'text': text}
    print(f'planner unavailable exit={p.returncode}', file=sys.stderr)
    return {'ok': False, 'retryable': True}


if __name__ == '__main__':
    request = json.loads(sys.stdin.buffer.read(32769))
    prompt = request['prompt']
    if not isinstance(prompt, str) or not 1 <= len(prompt) <= 10000:
        raise ValueError('invalid public prompt')
    try:
        result = plan(prompt)
    except (OSError, subprocess.TimeoutExpired) as error:
        print(type(error).__name__, file=sys.stderr)
        result = {'ok': False, 'retryable': True}
    print(json.dumps(result, ensure_ascii=False))
