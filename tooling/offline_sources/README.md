# 离线模型下载源实测（P0 测试组 QP）

测试时间：2026-12-19（UTC 12:49:52 直连批次；12:50:16 代理对照批次）。

## 结论（给实现组）

| 文件 | 推荐源 | 结论 |
|---|---|---|
| `embeddinggemma-2-740m.litertlm` | **魔搭 ModelScope** | 直连 5 秒并行实测通过：HTTP 206、`Range` 生效、8 MiB 前缀与本地官方文件逐字节一致、SHA-256/大小元数据与官方一致；TTFB 与吞吐均优于其他可用源 |
| `gemma-4-E2B-it.litertlm` | **魔搭 ModelScope** | 直连实测通过（同上）；HF-Mirror 也可用但重定向到境外 `cas-bridge.xethub.hf.co`，较慢 |
| 两个文件 | **魔乐 Modelers** | 仅 `embeddinggemma-2-740m.litertlm` 可用（大小/哈希/8 MiB 前缀一致）；**`gemma-4-E2B-it.litertlm` 不可用**：文件是 2026-10-15 上传的旧版本，大小、哈希、文件头均与官方不同 |
| 两个文件 | **HF-Mirror** | 内容验证通过（`x-linked-etag`、大小、8 MiB 前缀均与官方一致），但 `resolve` 302 到 `cas-bridge.xethub.hf.co`（CloudFront，境外），不是国内 CDN；可作备用源 |
| 两个文件 | **官方 Hugging Face** | 本机直连失败（`No route to host`，5 秒内 0 字节）；经 `127.0.0.1:7897` 代理对照也极慢：embeddinggemma 仅取到 157,809 字节即到 5 秒窗口，gemma-4 在 5 秒内未收到 CDN 响应头。不适合作为本机下载源 |

## 准确 URL

所有 URL 均为稳定入口；实测中它们会重定向到各自 CDN（重定向地址带临时签名，不应写死到代码里，应跟随 302/303）。

### 魔搭 ModelScope（推荐）

- `embeddinggemma-2-740m.litertlm`
  `https://modelscope.cn/models/litert-community/embeddinggemma-2-740m-litert-lm/resolve/master/embeddinggemma-2-740m.litertlm`
- `gemma-4-E2B-it.litertlm`
  `https://modelscope.cn/models/litert-community/gemma-4-E2B-it-litert-lm/resolve/master/gemma-4-E2B-it.litertlm`

直连重定向到 `https://cdn-lfs-cn-1.modelscope.cn/prod/lfs-objects/...`（Tengine 国内缓存）。模型文件条目元数据来自
`https://modelscope.cn/api/v1/models/<repo>/repo/files`（证据中已略去查询参数），返回 `Size` / `Sha256` 与官方一致。

### 魔乐社区 Modelers（仅 embeddinggemma 经验证）

- `embeddinggemma-2-740m.litertlm`（可用）
  `https://modelers.cn/coderepo/web/v1/file/litert-community/embeddinggemma-2-740m-litert-lm/main/media/embeddinggemma-2-740m.litertlm`
- `gemma-4-E2B-it.litertlm`（**存在但版本不同，禁止当作官方等价源**）
  `https://modelers.cn/coderepo/web/v1/file/litert-community/gemma-4-E2B-it-litert-lm/main/media/gemma-4-E2B-it.litertlm`

`embeddinggemma` 直连 303 到 `https://cdn.modelers.cn/lfs/e7/a8/a2204b91...`；元数据来自
`https://modelers.cn/coderepo/web/v1/file/<repo>/info`（证据中已略去查询参数）。

### HF-Mirror（内容已验证，境外 CDN）

- `https://hf-mirror.com/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/embeddinggemma-2-740m.litertlm`
- `https://hf-mirror.com/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm`

两者均直连 302 到 `https://cas-bridge.xethub.hf.co/xet-bridge-us/...`（CloudFront）。

### 官方 Hugging Face（仅作校验基准）

- `https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/embeddinggemma-2-740m.litertlm`
- `https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm`

## 官方校验数据（必须写入实现/下载校验）

本地缓存目录中的完整文件已只读计算 `sha256sum`，与官方 HF LFS 元数据完全一致：

| 文件 | 大小（字节） | SHA-256 | 文件头（hex，前 16 字节） |
|---|---:|---|---|
| `embeddinggemma-2-740m.litertlm` | 484,622,336 | `e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c` | `4c49544552544c4d0100000006000000` |
| `gemma-4-E2B-it.litertlm` | 2,481,831,936 | `3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415` | `4c49544552544c4d0100000009000000` |

魔乐 `gemma-4-E2B-it.litertlm` 的元数据（**不一致，拒绝**）：

- 大小 `2,588,147,712`（比官方多 106,315,776 字节）
- etag/哈希 `181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c`
- 上传提交 `5ee52afc874fad586064deb2be7a872f7e843bf1`，时间 `2026-10-15T02:42:27Z`
- 实测前 64 字节文件头为 `4c49544552544c4d0100000005000000...`，第 8–11 字节即与官方 `0100000009000000` 不同；8 MiB 前缀与本地文件不一致

## 直连 5 秒并行 GET 实测

命令：`python3 tooling/offline_sources/probe.py --out tooling/offline_sources/evidence/direct_5s.json`

- 8 个“模型×源”请求同时发起（线程屏障同步，实际启动偏移 0–0.41 ms），总批次耗时 5046 ms；
- 每个请求带 `Range: bytes=0-8388607`，单次最多接收 8 MiB，5 秒硬窗口；未下载完整文件；
- 探针不读取环境代理，以上均为电脑直连；响应均为 HTTP 206 且 `Content-Range: bytes 0-8388607/<总大小>`；
- 所有成功请求都 `truncated_by = requested_range_complete`（8 MiB 在 5 秒内传完）。

| 文件 | 源 | 结果 | 接收字节 | 首字节 TTFB | 总耗时 | 平均吞吐（整体） | 仅响应体吞吐 | 文件头一致性（8 MiB 前缀） | 源元数据一致性 |
|---|---|---|---:|---:|---:|---:|---:|---|---|
| embeddinggemma | 官方 HF | 失败：`OSError [Errno 113] No route to host`（connect 阶段，5044 ms） | 0 | — | 5044 ms | 0 | — | — | 一致 |
| embeddinggemma | HF-Mirror | 206，Range 生效 | 8,388,608 | 2280.6 ms | 4123.7 ms | 1.9400 MiB/s | 4.3406 MiB/s | 前 8 MiB 一致 | 一致 |
| embeddinggemma | 魔搭 ModelScope | 206，Range 生效 | 8,388,608 | 847.5 ms | 2116.6 ms | 3.7796 MiB/s | 6.3038 MiB/s | 前 8 MiB 一致 | 一致 |
| embeddinggemma | 魔乐 Modelers | 206，Range 生效 | 8,388,608 | 2038.6 ms | 4128.6 ms | 1.9377 MiB/s | 3.8277 MiB/s | 前 8 MiB 一致 | 一致 |
| gemma-4 | 官方 HF | 失败：`OSError [Errno 113] No route to host`（connect 阶段，5043 ms） | 0 | — | 5043 ms | 0 | — | — | 一致 |
| gemma-4 | HF-Mirror | 206，Range 生效 | 8,388,608 | 1632.4 ms | 3476.3 ms | 2.3013 MiB/s | 4.3386 MiB/s | 前 8 MiB 一致 | 一致 |
| gemma-4 | 魔搭 ModelScope | 206，Range 生效 | 8,388,608 | 645.8 ms | 1604.0 ms | 4.9875 MiB/s | 8.3492 MiB/s | 前 8 MiB 一致 | 一致 |
| gemma-4 | 魔乐 Modelers | 206，Range 生效，**内容不一致** | 8,388,608 | 1390.9 ms | 4772.4 ms | 1.6763 MiB/s | 2.3658 MiB/s | **不一致（首 64 字节已不同）** | **不一致（大小/哈希不同）** |

说明：

- “平均吞吐（整体）”= 接收字节 / 本次请求总耗时；“仅响应体吞吐”= 接收字节 / 首字节到结束的时间。两者均按 MiB/s（1 MiB = 1,048,576 字节）计，已写入 JSON 证据。
- `source_declared_sha256`、`response_headers.x-linked-etag`、`Content-Range` 总大小均与官方基准做了逐项比对；详见 `evidence/direct_5s.json` 每条结果的字段。
- 本地完整文件 SHA-256 校验见 `evidence/local_sha256sum.txt`、`evidence/local_cache_verification.json`；源站元数据快照见 `evidence/metadata_snapshot.json`。

## 代理对照（仅用于直连失败的官方 HF）

命令：
`python3 tooling/offline_sources/probe.py --proxy http://127.0.0.1:7897 --only-sources hf_official --out tooling/offline_sources/evidence/proxy_hf_official_5s.json`

| 文件 | 结果 | 接收字节 | 首字节 TTFB | 总耗时 | 平均吞吐（整体） | 文件头一致性 | 失败/说明 |
|---|---|---:|---:|---:|---:|---|---|
| embeddinggemma | 206，Range 生效；302 → `us.aws.cdn.hf.co` | 157,809 | 4308.7 ms | 5056.8 ms | 0.0298 MiB/s | 前 157,809 字节一致 | 5 秒窗口耗尽（`time_window`）；速度过慢，仅确认前缀与元数据一致 |
| gemma-4 | 失败：先收到官方 302（1963.5 ms），随后 CDN 响应头超时 | 0 | — | 5000.7 ms | 0 | — | `timeout_headers`（5 秒窗口）；未取到任何内容 |

结论：代理不能作为可靠下载通道；官方 HF 仅用于元数据/校验基准，不推荐实现组在目标机器上依赖它。

## 脱敏说明

- 所有提交文件中的 URL 已剔除查询参数、片段与用户信息；重定向 URL 只保留协议、主机与资源路径。
- 证据中的响应头仅保留协议与校验白名单字段（`accept-ranges`、`content-encoding`、`content-length`、`content-range`、`content-type`、`etag`、`last-modified`、去参数后的 `location`、`server`、`x-linked-etag`、`x-linked-size`、`x-repo-commit`、`x-xet-hash`）。
- 已剔除会话状态字段、敏感鉴权信息、临时签名、临时请求追踪标识、CDN 缓存节点信息与具体本机路径。
- 测试数据指标（状态码、接收字节数、Range/Content-Range、耗时、TTFB、吞吐量、前缀哈希、元数据哈希/大小）未做任何改动。
- `probe.py` 已同步实现相同脱敏：未来运行输出自动剥离 URL 查询串与敏感响应头，且不再记录本地文件路径。

## 证据文件清单

| 文件 | 内容 |
|---|---|
| `sources.json` | 4 个源 × 2 个文件的稳定 URL、官方大小/SHA-256、各源声明元数据及元数据 API 基址（均不含查询参数） |
| `probe.py` | 可复现探针（纯 Python 标准库；并发、5 秒窗口、单请求 8 MiB 硬上限、Range/重定向/时间/前缀比对） |
| `evidence/direct_5s.json` | 直连 8 路并行 GET 脱敏结果（含重置向链、白名单响应头、Range、TTFB、吞吐、前缀哈希、失败原因） |
| `evidence/proxy_hf_official_5s.json` | 官方 HF 经 `127.0.0.1:7897` 的 5 秒对照脱敏结果 |
| `evidence/metadata_snapshot.json` | 官方 HF / HF-Mirror / 魔搭 / 魔乐的目标文件元数据快照（大小、SHA-256/etag、提交） |
| `evidence/local_cache_verification.json`、`evidence/local_sha256sum.txt` | 本地缓存完整文件只读 SHA-256/大小/文件头校验（仅文件名，不含具体本机路径） |

## 复现步骤

```bash
# 1) 校验本地缓存中的完整文件（只读；可选）
sha256sum "$HOME/.cache/embeddinggemma-2-740m.litertlm" "$HOME/.cache/gemma-4-E2B-it.litertlm"

# 2) 直连 5 秒并行 GET（8 个请求，每请求最多 8 MiB，不下载完整文件）
python3 tooling/offline_sources/probe.py \
  --out tooling/offline_sources/evidence/direct_5s.json

# 3) 官方 HF 代理对照（仅直连 0 字节的源）
python3 tooling/offline_sources/probe.py \
  --proxy http://127.0.0.1:7897 --only-sources hf_official \
  --out tooling/offline_sources/evidence/proxy_hf_official_5s.json
```

元数据快照可由 `sources.json` 中的元数据 API 基址重新查询（证据与文档已去除查询参数；实际请求时按各平台文档传入所需分页/路径参数）。注意官方 HF API 在本机直连不通，需经代理：
`https://huggingface.co/api/models/<repo>/tree/main`；HF-Mirror 的 tree API 当前返回 429，可用 `resolve` 的 HEAD 响应头 `x-linked-size` / `x-linked-etag` 获取同等校验信息。
