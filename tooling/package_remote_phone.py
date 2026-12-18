"""生成可复制到远端 profile/plugins 下的独立 hermes-phone 插件。"""

import argparse
from pathlib import Path
import shutil

TOOLS = Path(__file__).resolve().parents[1] / 'tools'


def package(target: Path) -> None:
    target.mkdir(parents=True, exist_ok=False)
    shutil.copyfile(TOOLS / 'remote_phone.py', target / '__init__.py')
    for name in ('code_bridge.py', 'phone_sdk.py'):
        shutil.copyfile(TOOLS / 'hermes_plugin' / name, target / name)
    (target / 'plugin.yaml').write_text('''name: hermes-phone
version: 2.2.0
description: 从 Hermes Go 连接获取手机工具定义，调用转发给当前会话。
author: Hermes Go
provides_middleware:
  - tool_execution
''', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory', type=Path, help='输出父目录，拒绝覆盖已有插件')
    package(parser.parse_args().directory / 'hermes-phone')
