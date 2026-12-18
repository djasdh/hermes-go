"""为隔离模拟器生成三秒钟、带单音音轨的测试视频。"""

import argparse
from pathlib import Path
import subprocess
import tempfile


def prepare(serial: str) -> None:
    adb = ['adb', '-s', serial]
    if subprocess.check_output([*adb, 'shell', 'getprop', 'ro.kernel.qemu']).strip() != b'1':
        raise RuntimeError('仅允许隔离模拟器')
    with tempfile.TemporaryDirectory() as temp:
        path = Path(temp) / 'fixture.mp4'
        subprocess.run(['ffmpeg', '-loglevel', 'error', '-f', 'lavfi', '-i',
                        'testsrc2=size=160x120:rate=10:duration=3', '-f', 'lavfi', '-i',
                        'sine=frequency=440:duration=3', '-c:v', 'libx264', '-pix_fmt', 'yuv420p',
                        '-g', '10', '-c:a', 'aac', '-movflags', 'faststart', path], check=True)
        subprocess.run([*adb, 'shell', '-T', 'run-as io.github.djasdh.hermes_go sh -c '
                        "'mkdir -p cache && cat > cache/phone-chains.mp4'"], input=path.read_bytes(), check=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    prepare(parser.parse_args().serial)
