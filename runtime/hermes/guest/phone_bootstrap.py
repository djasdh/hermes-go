"""APK 内置插件的启动入口；更新插件后由 Node 接管同一组标准流。"""

import os
from importlib import import_module
from pathlib import Path
import sys
import tempfile
from zipfile import ZipFile


PLUGIN = "hermes-phone"


def install(archive: Path) -> None:
    from hermes_cli.config import atomic_config_write, get_config_path, read_user_config_raw

    config_path = get_config_path()
    plugins = config_path.parent / "plugins"
    target = plugins / PLUGIN
    marker = target / ".hermes-go"
    if plugins.is_symlink() or target.is_symlink() or marker.is_symlink() or (target.exists() and not marker.is_file()):
        raise ValueError("同名用户插件已存在，保留用户版本")
    plugins.mkdir(parents=True, exist_ok=True)
    with ZipFile(archive) as bundle, tempfile.TemporaryDirectory(dir=plugins, prefix=".install-") as tmp:
        staging = Path(tmp)
        for name in bundle.namelist():
            path = Path(name)
            if path.parent == Path(PLUGIN) and path.suffix in {".py", ".yaml"}:
                (staging / path.name).write_bytes(bundle.read(name))
        if not all((staging / name).is_file() for name in ("plugin.yaml", "__init__.py")):
            raise ValueError("手机插件包不完整")
        manifest = staging / 'plugin.yaml'
        plugin = import_module(PLUGIN)
        manifest.write_text(plugin.render_manifest(manifest.read_text(encoding='utf-8')), encoding='utf-8')
        if not target.exists():
            (staging / marker.name).touch()
            staging.rename(target)
        else:
            for source in staging.iterdir():
                dest = target / source.name
                if dest.is_symlink() or not dest.exists() or dest.read_bytes() != source.read_bytes():
                    source.replace(dest)

    # 仅首次部署时合并选择，之后尊重用户手动禁用或移出启用列表的决定。
    if marker.stat().st_size:
        print("[hermes-phone] 内置插件文件已同步", file=sys.stderr, flush=True)
        return
    config = read_user_config_raw(config_path)
    selection = config.setdefault("plugins", {})
    enabled = selection.setdefault("enabled", [])
    disabled = selection.get("disabled", [])
    if not isinstance(enabled, list) or not isinstance(disabled, list):
        raise ValueError("插件选择不是列表")
    if PLUGIN not in disabled and PLUGIN not in enabled:
        enabled.append(PLUGIN)
        atomic_config_write(config_path, config)
    marker.write_text("1", encoding="ascii")
    print(f"[hermes-phone] 插件已部署，启用={PLUGIN in enabled and PLUGIN not in disabled}", file=sys.stderr, flush=True)


if __name__ == "__main__":
    try:
        install(Path(sys.argv[0]))
    except Exception as error:
        # 不把配置正文写进日志；手机插件安装失败时聊天仍可用。
        print(f"[hermes-phone] 插件安装失败：{type(error).__name__}", file=sys.stderr, flush=True)
    os.execv(sys.argv[1], sys.argv[1:])
