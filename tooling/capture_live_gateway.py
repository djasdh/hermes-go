"""用 Hermes 原版 SessionEvents 发布合成任务，保存可重放的真实信封。"""

import json
import sys
from dataclasses import asdict
from pathlib import Path
from unittest.mock import patch

root = Path(sys.argv[1] if len(sys.argv) > 1 else '/opt/hermes-agent')
folder = Path(__file__).resolve().parents[1] / 'app/test/live'
desktop = json.loads((folder / 'desktop.json').read_text())
if json.loads((root / 'install-stamp.json').read_text())['commit'] != desktop['commit']:
    raise SystemExit('请使用与 Desktop 录制相同的 Hermes 版本')
sys.path.insert(0, str(root))
from gateway.session_contract import AdmissionReceipt, SessionRef
from gateway.session_events import SessionEvents
from gateway.session_surface import admit_surface
from tools import voice_live

stream = SessionEvents()
stream.epoch = '0123456789abcdef0123456789abcdef'
stream.execution = dict(admission_id='a', execution_generation=1, authority_epoch=1)
frames = []
stream.observers.add(frames.append)
receipt = AdmissionReceipt(ref=SessionRef('default', 'chat'), sequence=1,
                           status='started', outcome=None, **stream.execution)
for kind, payload in [
    ('message.start', {}),
    ('tool.start', {'tool_name': 'search', 'tool_call_id': 't'}),
    ('tool.complete', {'tool_name': 'search', 'tool_call_id': 't', 'is_error': False}),
    ('message.complete', {'text': desktop['calls'][0]['inputs'][-1]['response']['text']}),
]:
    stream.publish('chat', payload, event_type=kind)
# 屏蔽用户配置和网络，捕获原版发往模型服务的请求体，保留 SDP 尾部换行。
startup = {'sdp': 'v=0\r\ns=mock\r\n', 'history': desktop['history'][1]['output'][-2:]}
with (patch.object(voice_live, '_live_section', return_value={}),
      patch.object(voice_live, '_resolve_credentials', return_value=('mock', 'https://example.invalid')),
      patch.object(voice_live.urllib.request, 'urlopen') as send):
    send.return_value.__enter__.return_value.read.return_value = b'{}'
    voice_live.create_webrtc_session(startup['sdp'], startup['history'])
    startup['output'] = json.loads(send.call_args.args[0].data)
sample = dict(commit=desktop['commit'], startup=startup, receipt=asdict(receipt), events=frames,
              surface=admit_surface(desktop['calls'][0]['outputs'][0]))
(folder / 'gateway.json').write_text(json.dumps(sample, indent=2, ensure_ascii=False) + '\n')
