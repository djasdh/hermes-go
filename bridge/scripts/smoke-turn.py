"""用本地合成模型验证真实 Hermes Gateway 的澄清、历史和重连。"""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class SyntheticProvider(BaseHTTPRequestHandler):
    def reply(self, mime, body):
        self.send_response(200)
        self.send_header('Content-Type', mime)
        self.end_headers()
        self.wfile.write(body.encode())

    def do_GET(self):
        self.reply('application/json', '{"data":[{"id":"synthetic","object":"model"}]}')

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        tools = [item.get('function', {}).get('name') for item in data.get('tools', [])]
        ask = 'clarify' in tools and not any(item['role'] == 'tool' for item in data['messages'])
        answer = {'role': 'assistant', 'content': '已选择B。'}
        if ask:
            args = {'questions': [{'question': '选哪项？', 'choices': ['A', 'B']}]}
            answer = {'role': 'assistant', 'tool_calls': [{
                'id': 'call_ask', 'type': 'function',
                'function': {'name': 'clarify', 'arguments': json.dumps(args)},
            }]}
        finish = 'tool_calls' if ask else 'stop'
        base = dict(id='chatcmpl-1', model='synthetic', created=int(time.time()))
        if not data.get('stream'):
            choice = dict(index=0, message=answer, finish_reason=finish)
            self.reply('application/json', json.dumps(dict(**base, object='chat.completion', choices=[choice])))
            return
        if ask:
            answer['tool_calls'][0]['index'] = 0
        frames = []
        for delta, reason in [(answer, None), ({}, finish)]:
            choice = dict(index=0, delta=delta, finish_reason=reason)
            chunk = dict(**base, object='chat.completion.chunk', choices=[choice])
            frames.append('data: ' + json.dumps(chunk) + '\n\n')
        self.reply('text/event-stream', ''.join(frames) + 'data: [DONE]\n\n')


def exercise(child, hermes, profile):
    def send(key, action, **params):
        frame = dict(type='call', id=key, method=action, params=params)
        print(json.dumps(frame), file=child.stdin, flush=True)

    def connect(key):
        send(key, 'connect', mode='local', hermesBin=hermes, timeoutMs=65000)

    connect('open')
    answered = admitted = settled = False
    sid = None
    for line in child.stdout:
        msg = json.loads(line)
        if 'error' in msg:
            raise RuntimeError(msg['error'])
        key, result = msg.get('id'), msg.get('result')
        if key in ('open', 'reconnect'):
            if Path(result['profileId']).resolve() != profile.resolve():
                raise RuntimeError('Gateway 未使用隔离的 HERMES_HOME，停止测试')
            if key == 'open':
                send('create', 'desktop.request', method='session.create')
            else:
                send('resume', 'desktop.request', method='session.resume', params={'session_id': sid})
        elif key == 'create':
            sid = result['session_id']
            send('submit', 'desktop.request', method='prompt.submit', params={'session_id': sid, 'text': '请选择'})
        elif key == 'submit':
            assert result['admission_id'] != result['submission_id']
            admitted = True
        elif key == 'answer':
            assert result is True
            answered = True
        elif key in ('state', 'history', 'resume'):
            rows = result['messages'] if key == 'history' else result.get('desktopState', result)['state']['messages']
            parts = [part for row in rows for part in row['parts']]
            assert any('已选择B' in part.get('text', '') for part in parts), key
            tool = next(part for part in parts if part.get('toolName') == 'clarify')
            reply = tool['result']
            if isinstance(reply, str):
                reply = json.loads(reply)
            assert reply['responses'][0]['user_response'] == 'B', key
            if key == 'state':
                send('history', 'desktop.history', session_id=sid)
            elif key == 'history':
                send('disconnect', 'disconnect')
            else:
                assert answered and admitted
                print('通过：提交、澄清、工具结果、流式终态、REST 历史与重连恢复')
                return
        elif key == 'disconnect':
            connect('reconnect')
        elif msg.get('event') == 'desktop.changed' and sid and not settled:
            data = msg['data']
            assert data['session_id'] == sid
            patch = data['patch']
            if patch.get('prompts'):
                prompt = patch['prompts'][0]
                assert prompt['kind'] == 'clarify' and 'B' in prompt['choices']
                send('answer', 'desktop.answer', **prompt, profile=data['profile'], epoch=data['epoch'], answer='B')
            if patch.get('busy') is False:
                settled = True
                send('state', 'desktop.state', session_id=sid)
    raise RuntimeError('Bridge 在验收结束前退出或超时')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--hermes-bin', default='hermes')
    args = parser.parse_args()
    hermes = shutil.which(args.hermes_bin)
    if not hermes:
        parser.error('找不到 Hermes CLI')
    home = Path(tempfile.mkdtemp(prefix='hermes-smoke-'))
    profile = home / '.hermes'
    profile.mkdir()
    print(f'隔离目录：{home}，Gateway 空闲 30 秒后自动退出')
    env = dict(HOME=str(home), HERMES_HOME=str(profile), HERMES_NO_UPDATE_CHECK='1',
               PATH=os.environ['PATH'], LANG='C.UTF-8', NO_PROXY='127.0.0.1,localhost')
    with ThreadingHTTPServer(('127.0.0.1', 0), SyntheticProvider) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        (profile / 'config.yaml').write_text(f'''_config_version: 59
model:
  provider: custom
  default: synthetic
  api_mode: chat_completions
  base_url: http://127.0.0.1:{server.server_port}/v1
  api_key: synthetic-test-only
  context_length: 131072
gateway:
  unmanaged_idle_exit_seconds: 30
''')
        bridge = Path(__file__).resolve().parents[1] / 'dist/bridge.cjs'
        with subprocess.Popen(['node', bridge], env=env, text=True, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as child:
            deadline = threading.Timer(100, child.kill)
            deadline.start()
            try:
                exercise(child, hermes, profile)
            finally:
                deadline.cancel()
                child.stdin.close()
                try:
                    child.wait(timeout=6)
                except subprocess.TimeoutExpired:
                    child.kill()
                server.shutdown()


if __name__ == '__main__':
    main()
