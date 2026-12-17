#!/usr/bin/env python3
"""把 Flutter 3.44.8 的 Kotlin DSL 插件依赖放入独立的本地 Maven 仓库。"""

import argparse
import hashlib
import json
from pathlib import Path
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'runtime/hermes'))
import build_runtime
import dependency_cache


def pack(cache, target, license_file):
    # 只发布指定模块的 Maven 文件，不打包个人 Gradle 配置或二进制缓存索引。
    versions = {
        'org.gradle.kotlin': {'6.4.2'},
        'org.gradle.kotlin.kotlin-dsl': {'6.4.2'},
        'org.jetbrains.kotlin.jvm': {'2.2.20'},
        'org.jetbrains.kotlin': {'2.2.20', '2.2.21'},
        'org.jetbrains.kotlinx': {'1.8.0'},
        'org.jetbrains': {'13.0', '23.0.0'},
        'com.google.code.gson': {'2.11.0'},
        'com.google.errorprone': {'2.27.0'},
    }
    with zipfile.ZipFile(target, 'w', compression=zipfile.ZIP_DEFLATED) as bundle:
        bundle.write(license_file, 'Apache-2.0.txt')
        for group, allowed in versions.items():
            for path in sorted((cache / group).glob('*/*/*/*')):
                module, version, checksum, name = path.relative_to(cache / group).parts
                if version not in allowed or path.suffix not in ('.pom', '.module', '.jar'):
                    continue
                if module.startswith('kotlin-scripting-') or module in {
                    'kotlin-compiler-embeddable', 'kotlin-daemon-embeddable', 'kotlin-reflect',
                    'kotlin-assignment-compiler-plugin-embeddable', 'kotlin-sam-with-receiver-compiler-plugin-embeddable',
                    'kotlin-script-runtime', 'kotlin-build-tools-impl',
                }:
                    continue
                if hashlib.sha1(path.read_bytes()).hexdigest() != checksum.zfill(40):
                    raise SystemExit(f'Gradle 缓存损坏：{path}')
                bundle.write(path, f"{group.replace('.', '/')}/{module}/{version}/{name}")
    print(dependency_cache.digest(target), target.name)


def restore(cache, destination):
    spec = json.loads(dependency_cache.LOCK.read_text())['kotlin']
    archive = dependency_cache.asset(cache, spec, build_runtime.download)
    destination.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(archive) as bundle:
        bundle.extractall(destination)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--pack', type=Path)
    parser.add_argument('--license', type=Path)
    parser.add_argument('--modules', type=Path, default=Path.home() / '.gradle/caches/modules-2/files-2.1')
    parser.add_argument('--out', type=Path, default=build_runtime.DEFAULT_CACHE / 'kotlin-maven')
    args = parser.parse_args()
    if args.pack:
        if not args.license:
            parser.error('--pack 需要 --license 指定 Apache-2.0 许可文件')
        pack(args.modules, args.pack, args.license)
    else:
        restore(build_runtime.DEFAULT_CACHE, args.out)
