# Hermes Desktop 无界面子集

来源：[NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent/tree/446e305fe5508432c6980f06e43d92dab74d0ba0/apps/desktop/src)，MIT，见 `LICENSE`。同 `hermes-shared` 锁定在 `446e305fe5508432c6980f06e43d92dab74d0ba0`。

`python3 bridge/scripts/sync-desktop.py` 通过 `gh` 获取指定文件并校验原始 SHA-256。脚本记录完整路径及两个宿主适配点：`canonical-protocol.ts` 直接导入同版 shared 的 `randomUuid`；`single-flight-resume.ts` 去掉浏览器默认连接依赖，由 Bridge 显式指定连接。其余模块和执行帧按原字节保留。不要手改提取文件。

## 输入输出录制

在 `bridge/` 执行 `node --import tsx scripts/record-desktop.mts` 离线重放并逐字校验 `test/desktop-golden.json`。`npm run desktop:record` 显式更新基线；升级上游时先单独审查基线差异。录制脚本不加载 `bridge/src`，不访问真实账户、网络、模型或终端。

- `lib/execution-authority.frames.json` 来自官方 Gateway 捕获脚本；按顺序播放两个执行者、闲时改名、取消排队任务，再重放旧执行者帧。
- `app/session/hooks/use-message-stream/segment-identity-replay.test.tsx` 的分片、重发及跨段重复场景，另加本项目 UTF-16 重叠输入。录制的 `output` 保留输入坐标；Bridge 发出裁剪后的文本时同步修正起点。
- `api/canonical-prompt-owner.test.ts` 的同名会话与审批。比较实际 wire 方法和参数，按首次出现顺序替换随机请求 ID，保留重试 ID 的相等关系。
- `app/session/hooks/use-prompt-actions/single-flight-resume.test.ts` 的合并与跨后端隔离场景。假调用只记录次数和身份。

以上只运行相应官方模块的函数与类，不启动 Electron、React 或整个 Desktop 测试套件。
