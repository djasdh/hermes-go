"""按锁定的 Git 提交和内容摘要提取 Desktop 的无界面依赖。"""

import hashlib
from pathlib import Path
import subprocess


REV = '446e305fe5508432c6980f06e43d92dab74d0ba0'
TARGET = Path(__file__).resolve().parents[2] / 'third_party/hermes-desktop'
FILES = {
    'LICENSE': '15557f5853f3906298ffc1da1b977def39b65bd7f7c63d6cc3d5161ea5c505e3',
    'lib/execution-authority.ts': '8633271ec12f4470ba084d267467ee607ee68565f2bd940a466dc43c7b111aec',
    'lib/execution-authority.frames.json': 'e1c6bf9320849999e5fd0deb16dc67e535c1a671203ee0d3bb3bae7b1dcdcd8f',
    'app/session/hooks/use-message-stream/segment-identity.ts': 'eb8e0fa27d435833b384df9954ad8a8e171cfa0f0c35f99cc8d465c1ab2c22f7',
    'app/session/hooks/use-prompt-actions/single-flight-resume.ts': '9a5acc1703def9809eee6bb2a9d7fa695af57d1421e3adb1d583ae0f7f8f453a',
    'api/canonical-protocol.ts': '0f7d97e5f5f8f39a9b2530b33eea79ccccc888a800961608f2a20f8544f29b43',
}


def fetch(path, digest):
    source = path if path == 'LICENSE' else 'apps/desktop/src/' + path
    raw = subprocess.check_output([
        'gh', 'api', f'repos/NousResearch/hermes-agent/contents/{source}?ref={REV}',
        '-H', 'Accept: application/vnd.github.raw+json',
    ])
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError(f'{source} 摘要不一致')
    # 只改宿主依赖：复用同版 shared；Bridge 显式提供连接，禁止退回浏览器的全局连接。
    if path.endswith('canonical-protocol.ts'):
        raw = raw.replace(b"from '@hermes/shared'", b"from '../hermes-shared/src/session-http-mutations.ts'")
    if path.endswith('single-flight-resume.ts'):
        raw = raw.replace(b"import { ambientOwnerConnectionId, type ProfileScope } from '@/api/client'",
                          b"type ProfileScope = string | { connectionId: string; profile: string }\n"
                          b"const ambientOwnerConnectionId = (): string => ''")
    return raw


if __name__ == '__main__':
    files = {Path(path).name: fetch(path, digest) for path, digest in FILES.items()}
    TARGET.mkdir(exist_ok=True)
    for name, data in files.items():
        (TARGET / name).write_bytes(data)
