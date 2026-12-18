"""从手机运行时的注册表生成 Android 构建输入。"""

import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'tools'))
from hermes_mcp import phone


def native_schema(value):
    if isinstance(value, list):
        return [native_schema(item) for item in value]
    if not isinstance(value, dict):
        return value
    # 原生客户端的整数范围只接受描述文本。Python 仍按原始 schema 严格校验。
    bounds = {'minimum': '下限', 'maximum': '上限'}
    result = {k: native_schema(v) for k, v in value.items() if k not in bounds}
    for key, label in bounds.items():
        if key in value:
            result['description'] = f"{result.get('description', '')}（{label} {value[key]}）"
    return result


def generate(output: Path) -> None:
    rows = []
    for name in phone.GROUP_SPECS:
        description, schema = phone.TOOLS[name]
        row = json.dumps([name, description, native_schema(schema['properties']), schema.get('required', [])],
                         ensure_ascii=False, separators=(',', ':'))
        rows.append('    ' + json.dumps(row, ensure_ascii=False).replace('$', r'\$') + ',')
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text('package io.github.djasdh.hermes_go.phone\n\n'
                      'internal val phoneGroupSchemas = listOf(\n' + '\n'.join(rows) + '\n)\n',
                      encoding='utf-8')


if __name__ == '__main__':
    generate(Path(sys.argv[1]))
