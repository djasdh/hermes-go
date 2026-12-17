# Hermes Desktop 无界面子集

来源：[NousResearch/hermes-agent](https://github.com/NousResearch/hermes-agent/tree/446e305fe5508432c6980f06e43d92dab74d0ba0/apps/desktop/src)，MIT，见 `LICENSE`。同 `hermes-shared` 锁定在 `446e305fe5508432c6980f06e43d92dab74d0ba0`。

锁定版本在 `bridge/runtime.json`。先在 `bridge` 下用 Node 24 执行 `npm ci`，再从仓库根目录运行：

```sh
python3 bridge/scripts/sync-desktop.py --desktop /path/to/hermes-agent/apps/desktop
git diff --exit-code -- third_party/hermes-desktop
```

不带参数时仅通过 `gh` 下载顶层协议文件。完整同步从本地上游目录读取，按原始 SHA-256 校验，再改写导入或提取声明。`canonical-protocol.ts` 引用同版 shared 的 `randomUuid`，`single-flight-resume.ts` 的连接由宿主指定。

- `extract-state.mjs`、`extract-stream.mjs`：官方会话缓存、恢复判定、流式 Hook、消息、工具及 Nano Stores 状态。`stream-host.ts` 和 `headless-gateway.ts` 是本项目的无界面适配；React 生命周期、窗口、声音等副作用由宿主隔离。
- `extract-history.mjs`、`extract-interactions.mjs`：REST 游标与分页、审批/澄清和 ServerRequest store；连接凭据及请求路由由 Node 提供。
- `extract-journal.mjs`：仅提取私有文件原子替换、`preparedJournal` 及客户端提交键声明。
- `extract-live-session.mjs`、`extract-live-hook.mjs`：GPT-Live 会话、线路协议、委托、朗读与对话 Hook。浏览器媒体对象由 Android WebRTC 代理，Gateway 请求使用当前连接的 REST 凭据。
- `extract-transcript.mjs`：按 `transcript-sources.json` 锁定参与打包的源码，用 esbuild 提取历史合并、排队、回执和运行中消息日志，注入会话存储与只在本次调用生效的更新函数。仅升级上游且核对基线后使用 `--update-lock`。

不要手改自动生成的文件。Nano Stores 的 MIT 许可随 `bridge.cjs` 分发。

## 输入输出录制

在 `bridge/` 执行 `node --import tsx scripts/record-desktop.mts` 离线重放并逐字校验 `test/desktop-golden.json`。`npm run desktop:record` 显式更新基线；升级上游时先单独审查基线差异。录制脚本不加载 `bridge/src`，不访问真实账户、网络、模型或终端。

- `lib/execution-authority.frames.json` 来自官方 Gateway 捕获脚本；按顺序播放两个执行者、闲时改名、取消排队任务，再重放旧执行者帧。
- `app/session/hooks/use-message-stream/segment-identity-replay.test.tsx` 的分片、重发及跨段重复场景，另加本项目 UTF-16 重叠输入。录制的 `output` 保留输入坐标；Bridge 发出裁剪后的文本时同步修正起点。
- `api/canonical-prompt-owner.test.ts` 的同名会话与审批。比较实际 wire 方法和参数，按首次出现顺序替换随机请求 ID，保留重试 ID 的相等关系。
- `app/session/hooks/use-prompt-actions/single-flight-resume.test.ts` 的合并与跨后端隔离场景。假调用只记录次数和身份。

另有 `record-{actions,history,recovery,session,stream}.mjs` 和 `record-renderer.test.tsx`；后者在上游 React/Vitest 环境录制真实 `useMessageStream`。对应冻结 JSON 存放在 `bridge/test/`，日常测试只重放，不以宿主当前输出覆盖预期。
