"""生成和使用不含 Bridge 的 ARM64 依赖包。只从锁文件指定的 Release 读取。"""

import argparse
import base64
import csv
import hashlib
import io
import json
import lzma
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
LOCK = HERE / 'dependencies.lock.json'
BRIDGE = 'opt/hermes-go/bridge/bridge.cjs'
LIBRARIES = ('libproot.so', 'libproot-loader.so', 'libtalloc.so', 'libandroid-shmem.so')


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def asset(cache, spec, download):
    name = spec['file']
    target = cache / 'release' / spec['tag'] / name
    if target.is_file() and digest(target) == spec['sha256']:
        return target
    target.parent.mkdir(parents=True, exist_ok=True)
    url = f"https://github.com/djasdh/hermes-go/releases/download/{spec['tag']}/{name}"
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        path = download(url, Path(tmp) / name, spec['sha256'])
        if digest(path) != spec['sha256']:
            raise SystemExit(f'缓存摘要不匹配：{name}')
        os.replace(path, target)
    return target


def normalize_scripts(pylib):
    # uv 的控制台脚本带有构建机解释器路径。替换为 guest 路径，并同步 wheel 的 RECORD。
    replacements = {}
    for path in (pylib / 'bin').iterdir():
        data = path.read_bytes()
        if not data.startswith(b'#!'):
            continue
        data = b'#!/opt/hermes-go/python/bin/python3.14\n' + data.split(b'\n', 1)[1]
        replacements['bin/' + path.name] = data
    for path in pylib.glob('*.dist-info/RECORD'):
        rows = list(csv.reader(path.read_text().splitlines()))
        changed = False
        for row in rows:
            if row[0] in replacements:
                data = replacements[row[0]]
                sha = base64.urlsafe_b64encode(hashlib.sha256(data).digest()).rstrip(b'=').decode()
                row[1:] = ['sha256=' + sha, str(len(data))]
                changed = True
        if changed:
            text = io.StringIO()
            csv.writer(text, lineterminator='\n').writerows(rows)
            replacements[path.relative_to(pylib).as_posix()] = text.getvalue().encode()
    return {'opt/hermes-go/pylib/' + key: value for key, value in replacements.items()}


def pack(work, target, expected):
    abi = expected['abi']
    archive = work / 'assets/runtime' / f'hermes-rootfs-{abi}.tar.xz'
    stamp = json.loads((work / 'build-stamp.json').read_text())
    if (stamp['hermesSource'] or stamp.get('dependencyInputs') != expected
            or stamp['locksSha256'] != expected['pythonLocks']
            or stamp['archiveSha256'] != digest(archive) or stamp['abi'] != abi):
        raise SystemExit('请使用锁定的上游源重新生成干净的运行时')
    changes = normalize_scripts(work / 'rootfs/opt/hermes-go/pylib')
    total = 0
    with zipfile.ZipFile(target, 'w') as bundle:
        # 依赖流仅含完整 tar 条目。最终构建把 Bridge 条目和 tar 结束块写到第二个 XZ 流。
        with bundle.open('base.xz', 'w') as raw, lzma.open(raw, 'wb', preset=6) as output, \
                tarfile.open(archive, 'r:xz') as source:
            for member in source:
                name = member.name.removeprefix('./')
                if name in (BRIDGE, 'opt/hermes-go/pylib/.lock'):
                    continue
                data = changes.get(name)
                if data is not None:
                    member.size = len(data)
                output.write(member.tobuf())
                if member.isfile():
                    if data is not None:
                        output.write(data)
                    else:
                        shutil.copyfileobj(source.extractfile(member), output)
                    output.write(b'\0' * (-member.size % tarfile.BLOCKSIZE))
                    total += member.size
        for name in LIBRARIES:
            bundle.write(work / 'jniLibs' / abi / name, name)
        bundle.writestr('inputs.json', json.dumps({'inputs': expected, 'bytes': total}, sort_keys=True))


def assemble(package, expected, archive, jni, bridge):
    with zipfile.ZipFile(package) as bundle:
        metadata = json.loads(bundle.read('inputs.json'))
        if metadata['inputs'] != expected:
            raise SystemExit('依赖缓存与当前 ABI、运行时版本或锁文件不一致，请重新发布缓存')
        jni.mkdir(parents=True, exist_ok=True)
        for name in LIBRARIES:
            path = jni / name
            path.write_bytes(bundle.read(name))
            path.chmod(0o755)
        archive.parent.mkdir(parents=True, exist_ok=True)
        with archive.open('wb') as out, bundle.open('base.xz') as base:
            shutil.copyfileobj(base, out, length=1024 * 1024)
            with tarfile.open(fileobj=out, mode='w:xz') as tail:
                info = tarfile.TarInfo('./' + BRIDGE)
                info.size = bridge.stat().st_size
                info.uname = info.gname = 'root'
                with bridge.open('rb') as stream:
                    tail.addfile(info, stream)
        return metadata['bytes'] + info.size


if __name__ == '__main__':
    import build_runtime as builder

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('work', type=Path, help='从上游构建的 arm64-v8a 输出目录')
    parser.add_argument('target', type=Path)
    args = parser.parse_args()
    pack(args.work, args.target, builder.dependency_inputs('arm64-v8a', builder.RUNTIME_CONTRACT))
    print(digest(args.target), args.target.name)
