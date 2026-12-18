# ObjectBox Java/Kotlin Android 存储候选核查

核对日期：2026-12-19。对应需求见 [offline-search-contracts.md](../offline-search-contracts.md)（下文 M03、M09）。

方法：核对 Maven Central 制品、官方文档/源码、GitHub 发布与 issue；在独立目录 `/home/umr/.cache/hgo-compare/objectbox` 用 Linux x86_64 JVM 17 做最小实测（ObjectBox Java 5.4.2 与 6.0.0-rc 的 Linux 原生库），**未使用 adb/模拟器，未修改项目依赖**。标注 **[实测]** 的结果来自本机 JVM/Linux，不等同 Android 真机；Android 侧仅做 AAR 制品检查，性能、功耗、内存与真机行为均未验证。

## 关键决策点

1. **许可证是首要阻断点**：语言绑定/API 为 Apache-2.0，代码生成器与 Gradle 插件为 AGPL-3.0，但**原生运行时库是专有的 ObjectBox Binary Licence**（可撤销、禁止修改/反向工程、条款可单方更新、含匿名使用信息收集条款）。Hermes Go 以 AGPL-3.0 分发，引入该原生库存在直接的许可证兼容与对应源码义务冲突，未经法务/厂商确认不应采用。
2. **最新稳定版 5.4.2 的过滤向量检索不可满足 M03**：它先 ANN 取最近邻再应用普通条件。[实测] 5000 条 768 维向量中，来源过滤有 24 条匹配却返回 0 条；时间过滤有 50 条匹配返回 0 条；组合过滤有 25 条匹配返回 0 条（K=10）。6.0.0-rc 改为最近匹配对象并可返回 K=10，但截至核对日仍是预发布版（2026-11-17），且过滤候选超过阈值后有明确“不足 K”上限。
3. **同线程读快照陷阱 [实测]**：在两个版本上，一次向量查询后，同一线程后续 `put/remove` 对向量搜索不可见，直到 `closeThreadResources()` 或显式 `runInReadTx`；这会影响增量建库、通知更新、删除后立即搜索。应用必须用显式写事务 + 显式读事务（或由托管线程池清理线程资源），并在 Android 真机复验。
4. **无内置全文检索、无 SQL JOIN/聚合**：只有 `contains/startsWith/endsWith` 等条件，不能替代 M09 的中文分词/全文索引；关系只有 ToOne/ToMany/backlink 与 link 查询，无 SQL join、GROUP BY、跨 Box 聚合，且无级联删除。M03/M09 需要应用层自行维护外部 String ID、去重键、分来源计数与空间存储统计。
5. **Android 基础项合格但 APK 增量约 2.6 MB/ABI**：[实测] AAR 含 arm64-v8a 与 x86_64，`minSdk=21`（项目为 26），arm64/x86_64 `.so` 的 ELF LOAD 对齐均为 `0x4000`（16 KB）；无权限声明、无网络依赖声明。未实际打 APK，按制品大小推断单 ABI 未压缩增量约 2.5–2.8 MB。
6. **768 维与单空间可行**：`@HnswIndex(dimensions=768, distanceType=COSINE)` 在两个版本均可建索引、查询、更新、删除。所有空间共用同一 HNSW 索引，只能靠 `spaceId` 条件隔离；不同维度/模型空间不能并存于同一索引（6.0 才支持运行期 late-init 重配整个索引）。零向量会被接受，必须由应用层拒绝。

## 1. 发布包、许可与维护

| 版本 | 日期 | 状态 | 证据 |
|---|---|---|---|
| 5.4.2 | 2026-05-06 | 最新非预发布稳定版 | GitHub Release `V5.4.2`，Maven Central `io.objectbox:objectbox-java:5.4.2` |
| 6.0.0-rc | 2026-11-17 | 预发布（GitHub `prerelease=true`；Maven metadata 的 latest/release 已指向它） | Release `V6.0.0-rc`，commit `c4aa1b7` |
| 6.0.0-beta → rc | 2026-07-15 → 2026-11-17 | 4 个月仍为 rc | GitHub Releases API |

- 6.0.0-rc 要求 Android 应用 `compileSdk 36`、Gradle ≥ 8.3、`objectbox-kotlin` 需 Kotlin ≥ 2.2.0；项目当前 `compileSdk=36`、Gradle 9.3.1、AGP 9.1.0、Kotlin 2.4.0，**配置元数据上兼容**，但本次未构建验证。
- 维护风险：原生引擎闭源，由 ObjectBox Ltd 单一厂商维护；16 KB 支持 issue [#1178](https://github.com/objectbox/objectbox-java/issues/1178) 从 2024-05-16 到 2025-06-02 才关闭（里程碑 4.1.0）；Dart 共享引擎的 HNSW 大批量删除性能 issue [#710](https://github.com/objectbox/objectbox-dart/issues/710) 自 2025-02 仍开放；6.0 修复过滤检索依赖长期未 GA 的 rc。官方 FAQ 称当前许可为临时方案。
- 许可分层（以制品 POM 与仓库为准）：

| 组件 | 许可 | 证据 |
|---|---|---|
| Java API / 源码仓库代码 | Apache-2.0 | `objectbox-java-5.4.2/6.0.0-rc.pom`、`objectbox-java-api` sources 文件头、仓库 `README.md`。README 明确“仅适用于本仓库代码”，其余组件另见 `objectbox.io/faq/#license-pricing` |
| 原生运行时库（`objectbox-android-db` AAR / `objectbox-linux`） | **ObjectBox Binary Licence** | 两个版本的 `objectbox-android-db-*.pom` `<licenses>` 第一项即 “ObjectBox Binary Licence — Includes ObjectBox Native Runtime Library”；[许可全文](https://objectbox.io/0209-ob-binary-license/) 第 2 条限非排他、不可转让、不可再许可、可撤销、royalty-free 的 Application 使用许可，禁止修改/反向工程，第 8 条可随时更新条款，第 11 条声明可收集匿名使用信息；另含 FlatBuffers(Apache-2.0)、LMDB(OpenLDAP-2.8) |
| 代码生成器 / Gradle 插件 | AGPL-3.0 | `objectbox-java-generator` 仓库许可为 AGPL-3.0；[实测] 运行 `objectbox-processor` 打印 “ObjectBox Generator … Licensed under GNU Affero General Public License, Version 3” |

> Binary Licence 并非“禁止商用”的收费许可，但其专有、可撤销、限制修改/反向工程及使用信息条款与 AGPL-3.0 的分发义务不兼容风险很高；若确需采用，应取得厂商书面说明/商业许可并完成法务审查。

## 2. Android 制品核查

以下为 **[实测]** 下载 Maven Central AAR 后的检查（sha256 见复现命令）：

| 项 | 5.4.2 | 6.0.0-rc |
|---|---|---|
| `objectbox-android-db` AAR 大小 | 3,512,664 B | 3,784,495 B |
| `jniLibs` ABI | arm64-v8a, armeabi-v7a, x86, x86_64 | 同上 |
| arm64-v8a `libobjectbox-jni.so` | 2,576,608 B（2.46 MiB） | 2,725,792 B（2.60 MiB） |
| x86_64 `libobjectbox-jni.so` | 2,604,856 B（2.48 MiB） | 2,775,944 B（2.65 MiB） |
| ELF LOAD `align`（arm64-v8a / x86_64） | 全部 `0x4000` | 全部 `0x4000` |
| `AndroidManifest.xml` | `minSdkVersion=21`，无权限 | 同左 |
| `aar-metadata` `minCompileSdk` | 1 | 36 |
| 运行时依赖包 | `objectbox-java` + `objectbox-android-db` | 同左 |

- **16 KB [实测/文档]**：两版本两个目标 ABI 的 LOAD 段对齐均满足 16 KB。issue [#1178](https://github.com/objectbox/objectbox-java/issues/1178) 确认 4.1.0+ 修复，Google Play 自 2025-11-01 要求面向 Android 15+ 的新应用/更新支持 16 KB（[#1212](https://github.com/objectbox/objectbox-java/issues/1212)）。最终 APK 还需检查 zip 对齐；本次未构建 APK，未验证 `zipalign`/Android 真机加载。
- **离线 [制品证据]**：AAR manifest 无 `INTERNET` 权限；`objectbox-android-db` POM 无 Sync/网络依赖，Sync/Admin 是另外的制品。未做断网抓包/真机运行验收（AAR 证据不等于 T1 通过）。
- **APK 增量 [实测制品 + 推断]**：项目 `minSdk=26`，按官方 FAQ，minSdk ≥ 23 时 AGP 默认 `extractNativeLibs=false`，`.so` 不压缩存放；单 ABI APK 原始增量约 **2.58 MB（5.4.2 arm64）/ 2.60 MB（x86_64）或 2.73/2.78 MB（6.0-rc）**，同时携带 arm64+x86_64 约 **5.2–5.5 MB**。若被压缩，zlib-9 估算单 ABI 约 0.82–0.98 MB（仅估算，不是 APK 打包实测）。官方 FAQ 另给出旧版本 AAB/按 ABI 分发下载增量约 0.6 MB/架构、minSdk≥23 原始文件增量约 6.1 MB（多 ABI）的历史数据。
- **构建项**：`objectbox-android` AAR 仅 11–12 KB 且依赖 `objectbox-android-db`；Gradle 插件/kapt 会在编译期下载代码生成器并生成 `MyObjectBox`、`*_` 类与 model JSON。6.0 支持实验性 KSP；AGP 9.x 的 kapt 需按官方 README 使用 `com.android.legacy-kapt`（文档证据，未在本项目应用）。

## 3. 768 维向量/HNSW、过滤与更新实测

测试实体：`Doc` 含 `@Id long id`、`@Index source`、`@Index sourceTime`、`@Index space`、`text`、`@HnswIndex(dimensions=768, distanceType=COSINE) float[] vector`。N=5000 条确定性随机归一化 768 维向量，单事务批量写入（含建索引）约 2.5–2.8 秒（Linux JVM，不能代表 Android CPU）。查询 K=10，`findIdsWithScores()`。

### 3.1 外部向量与索引语义（文档 + 实测）

- 768 维为“外部模型生成、显式传入”的向量；ObjectBox 不内置模型推理。向量属性必须存入实体，HNSW 只是索引；没有“只存外部向量引用而向量不入库”的索引模式（官方文档说明可用仅含向量与 ID 的实体）。[实测] 768 维可建索引、更新、删除。
- 官方 `@HnswIndex` Javadoc：维度少的向量被忽略，维度多的只取前 `dimensions` 维；[实测] 插入 767 维向量不报错但搜不到。**零向量 `put` 被接受**（[实测] 返回 id），零向量、非有限值、维度冲突必须由 M03 应用层前置校验。
- 所有 `spaceId` 共用一个索引，空间隔离只能通过过滤 `spaceId` 实现；不同维度的空间不能共用一个 HNSW 属性。6.0 的 `@HnswFlags(lateInit=true)` + `initHnswIndex` 可在运行期初始化/更改索引维度，但仍是整索引统一参数、变更会重索引；5.4.2 维度只能编译期固定。
- 6.0 新索引（≥32 维）默认内存 TurboQuant4（约全精度 1/8 内存），磁盘仍存全精度向量；5.4.2 无此特性。
- COSINE 返回的是**距离**（Javadoc：0 同向、1 正交、2 反向）；[实测] 同向量得分 0。因此相似度 `= 1 - score`，`minScore` 需应用层按 `score <= 1 - minScore` 过滤。API 无 `minScore/maxDistance` 查询阈值，只能后置过滤；5.4.2 后置过滤同样会造成结果不足 K。

### 3.2 预过滤是否不足 K（核心差异）

[实测] 同一数据与查询，返回条数（K=10）：

| 场景（匹配数） | 5.4.2 | 6.0.0-rc |
|---|---|---|
| 无过滤 | 10 | 10 |
| 来源 `source=1`（24 条），查询向量取 source=0 的文档 | **0** | 10 |
| 来源 `source=1`，查询向量取其中一条 | **1** | 10 |
| 时间 `between(100000,149999)`（50 条），查询向量在范围外 | **0** | 10 |
| 时间过滤，查询向量在范围内 | **2** | 10 |
| `space="B"`（2500 条），查询向量在 space A | **6** | 10 |
| `excludeIds=[doc0]` | **9**（10 条去 1 条后不补足） | 10 |
| 组合：source+space+时间+excludeIds（25 条） | **0** | 10 |

- 5.4.2 行为符合 6.0 Release Notes 的描述：先在全部对象中取最近邻，再应用其他条件，故严格过滤下经常少于 K 甚至为 0。**若锁在 5.4.2，M03 按来源/时间的向量检索无法满足“返回至多 K 条且足够”的契约**，只能应用层放大 K/全表扫描兜底（无保证且代价高）。
- 6.0.0-rc 在上述 5000 规模、过滤命中 23/24/25/50/2500 时均返回 10 条。但官方 Javadoc 明确限制：[实测] 将单查询 `bruteForceMaxCandidates` 设为 1 且 `filteredSearchMaxNodes=1` 时候选 23 条的查询返回 **0**；把 `filteredSearchMaxNodes` 提到 100000 后恢复 **10**。
  - `bruteForceMaxCandidates` 默认 10,000：其他条件/索引查询出的候选数 ≤ 该值时用暴力精确距离；超过则转入带过滤的图搜索。
  - `filteredSearchMaxNodes` 默认 25,000：达到上限时“返回已找到的匹配对象，可能少于请求数”（Javadoc 原文）。可通过对索引注解或查询参数调高，但会增加延迟；严格过滤的大规模数据需实测验收，不能假定恒可返回 K。
- 过滤字段必须建 `@Index` 才能有效缩小候选（Javadoc：索引属性用于查询；字符串条件默认大小写敏感，忽略大小写用 `StringOrder.CASE_INSENSITIVE`）。

### 3.3 更新/删除与线程快照（重要）

- [实测] 用显式 `runInTx` 写、`runInReadTx` 读时：5.4.2 与 6.0.0-rc 均可正确更新向量（新向量最近邻为自身、旧向量不再命中）、`Box.remove(id)` 删除后不可搜、`Query.remove()` 按过滤删除返回删除数（5.4.2 删除 10 条后 `count=0`；6.0-rc 另验证刷新读后对应向量不可搜）。6.0 Release Notes 称 HNSW 删除速度较 5.4.2 提升 7–45 倍（未做性能实测）。
- [实测，两版本] **隐式读取陷阱**：线程执行过一次带 `findIdsWithScores()` 的向量查询后，后续同一线程的写入在向量搜索中不可见（例：5.4.2 首次查询后插入第二条，同线程仍返回 1 条；新线程或 `closeThreadResources()`/`runInReadTx` 返回 2 条；6.0-rc 同样出现）。普通 `count` 查询未触发此现象，触发点与 HNSW 查询的线程本地读资源有关（推断，官方未检索到明确说明）。
  - 影响：增量建库、更新/删除后立即查询若都在同一线程用隐式读，会“看似没更新”。**M03 必须把每次搜索包在显式 `runInReadTx` 中，或写入后在受管线程池/新线程读取；不能依赖隐式查询的“立即可见”**。真机是否同样表现需按 T5/T8 验收。
- [实测] 删除功能可用，但 ToMany 关系文档提示反向链接/关系对象有缓存、`remove` 关系不等于删除目标对象、无级联删除；清理索引必须应用层显式处理。

### 3.4 存储体积实测

[实测] 5000 条 768 维初始记录外加少量测试记录，最终 `count=4992` 时 `data.mdb` 目录磁盘大小：5.4.2 为 **23,298,048 B（22.2 MiB）**，6.0.0-rc 为 **23,158,784 B（22.1 MiB）**。原始向量数据约 5000×768×4 = 14.65 MiB；含 HNSW、文本与索引的实测总占用约 4.6 KiB/条。未测 Android 的 HNSW 内存峰值（6.0 TQ4 内存收益来自 Release Notes，未实测）。

## 4. 全文、跨对象关系与 M03/M09 映射限制

- **全文检索**：官方文档与 API 没有全文索引、分词器、BM25/相关度排序或中文分词，仅 `contains/startsWith/endsWith`（及 `StringOrder`）；`@Index` 说明索引用于查询条件，但 `contains` 的索引利用与扫描代价官方未给出保证。[实测] `contains("开会")` 与 `startsWith("明天")` 在 5000 条中均返回 500 条（精确子串匹配可用），但未测大规模性能。M09 的中文关键词查询只能：直接 `contains`（可能是全量扫描，需真机压测）或应用层维护 n-gram/倒排索引（额外复杂度与存储）。
- **跨对象关系**：提供 `ToOne`/`ToMany`/`@Backlink`、link/backlink 与 `relationCount` 条件；没有 SQL JOIN、GROUP BY、任意跨 Box 聚合或子查询。[文档] ToMany 首次访问后缓存，别处修改后需重新取实体或 `reset()`；删除关系不删除目标对象，无级联删除；关系只是 ID 链接，不能替代物化/反规范化。M03/M09 应按单实体（字段内联）建模，不要依赖跨对象关系做过滤或计数。
- **String ID**：`@Id` 只能是 `long`。官方文档建议外部 String ID 建模为普通属性并加 `@Index`/`@Unique`，通过查询定位后 `put` 更新；`@Unique`/`@Index` 仅字段级，**不支持复合唯一约束/复合索引**（`@Target(FIELD)`）。M03 的 `id` 与 M09 的 `recordId` 均需额外唯一字符串列或应用映射；M03 的多字段去重键需应用层编码成唯一键或维护映射表。
- **统计与清理**：`Box.count()` 可计数；无内置按 `spaceId` 的 `sourceCount`、去重计数或单空间 `storageBytes`，`getDbSizeOnDisk()` 返回整库大小；需要应用层维护来源计数/空间占用，或按空间拆库（但拆库会带来多 Store/索引开销，且 HNSW 参数按 Store 固定）。`deleteByFilter` 可用 `Query.remove()`（[实测] 可用），`clear` 可用删除/重建实现。M03 应把向量与元数据放同一实体，避免跨对象关联；M09 通知历史与 M03 向量若分 Box，删除通知历史时必须在同一写事务中手动删对应向量，防止“已删历史被补索引复活”。

## 5. Hermes Go 应用层须写什么（若通过许可审查）

- **构建与生成**：接入 `io.objectbox` Gradle 插件 + kapt（AGP 9 用 `com.android.legacy-kapt`，或评估 6.0 实验性 KSP），提交/管理 `objectbox-model.json` 与 UID 以支持升级迁移；用 processor 生成 `MyObjectBox`、`*_` 类；不要引入 Sync/Admin/objectbrowser 制品。
- **实体与字段**：单实体 `VectorRecord`（内部 `@Id long id`，`@Unique @Index String recordId`，`@Index spaceId/sourceType/sourceId/modality`，`startMs/endMs/sourceTime/sourceVersion/createdAt/updatedAt`，`@HnswIndex(dimensions=768,distanceType=COSINE) float[] vector`）；`NotificationRecord` 同样用内部 long id + 唯一 `recordId`，文本 `text` 设索引/或另建应用层倒排，时间、包名、状态字段建索引；两 Box 共享一个 Store 由调用者传入 `BoxStoreBuilder.directory(...)`。同维度（768）所有空间共用索引并通过 `spaceId` 过滤；若未来出现不同维度模型空间，必须拆库/拆实体或拒绝，不能混入同一索引。
- **写入校验与 ID/去重**：`put` 前检查 `vector.size==768`、全部有限、L2 范数非零；拒绝同 space 维度冲突；`@Unique` 冲突或显式查重处理 upsert（外部 String ID 查询+put，批量放 `runInTx`）。复杂唯一键（如 space+sourceId+modality+时间段）由应用维护唯一键列或查询；`updatedAt` 与向量更新必须同事务。
- **查询契约实现**：所有搜索包在 `store.runInReadTx { ... }`（规避同线程快照，见 3.3）；用 `findIdsWithScores()` 取有序距离，`similarity = 1 - score`，`minScore` 后置过滤（需要时放大请求数并截断）；`excludeIds` 用 `id.notOneOf(...)`；`filter` 映射为 `spaceId equal`、`sourceType/sourceId/modality oneOf`、时间 `between`（确保区间端点半开闭符合 M03，可按需要 ±1ms 调整）。
- **K 条保证与回退**：6.0 下对过滤命中数可能超过 10,000 或图探索上限的场景，按实测延迟调高 `filteredSearchMaxNodes`/`bruteForceMaxCandidates`，并检测返回数 < K 时向调用方报告不完整或走应用层候选/全量回退；5.4.2 过滤检索本身不满足，需避免或自行做全表/放大扫描（不推荐）。把每空间模型/维度、索引版本和覆盖率单独持久化，模型/空间不可混排。
- **全文与通知**：M09 关键词先用带索引过滤条件缩小（应用/时间/状态）再 `contains`（大小写按 M09 预期传 `CASE_INSENSITIVE`）；大历史量需自建 n-gram/倒排或按 T5 压测决定；独立处理通知 posted/updated/removed/重启后补索引、保留期限 prune，以及删通知时同事务删向量。
- **清理与统计**：维护每空间 recordCount/sourceCount/storageBytes（Store 总量可用 `getDbSizeOnDisk()`，分空间需自记或拆库）；清理过期/撤销授权/媒体失效记录时用 `Query.remove()` 或 `Box.remove(ids)`，与向量同实体事务提交；定期核验索引与业务表一致性。
- **线程与生命周期**：一个进程单例 `BoxStore` 由业务持有/关闭；查询对象不可跨线程复用（用 `QueryThreadLocal`/`copy` 或每次新建）；后台索引用 ObjectBox 提供的线程池/协程调度器或确保线程资源被清理；UI 不直接阻塞执行建库/大查询；原生库 ABI 加载、增量索引进度恢复、删除性能按 T5/T8 做 Android 真机验收。
- **许可与发布**：在接入前完成原生 Binary Licence 与 AGPL-3.0 的兼容性/商业条款确认；随包保留许可文本与第三方声明，确认是否需要去除遥测/联系厂商确认“使用信息”条款；在 APK 构建后验证 16 KB zip 对齐与各 ABI 加载。

## 6. 复现命令与证据

### 6.1 制品与版本

```sh
# 版本/日期
curl -fsSL https://repo1.maven.org/maven2/io/objectbox/objectbox-android/maven-metadata.xml
gh api repos/objectbox/objectbox-java/releases --paginate \
  --jq '.[] | [.tag_name,.published_at,.prerelease] | @tsv'

# AAR / POM / native 库（以 5.4.2 与 6.0.0-rc 为例）
cd /home/umr/.cache/hgo-compare/objectbox
for v in 5.4.2 6.0.0-rc; do
  curl -fsSL -O "https://repo1.maven.org/maven2/io/objectbox/objectbox-android/$v/objectbox-android-$v.aar"
  curl -fsSL -O "https://repo1.maven.org/maven2/io/objectbox/objectbox-android-db/$v/objectbox-android-db-$v.aar"
  curl -fsSL "https://repo1.maven.org/maven2/io/objectbox/objectbox-android-db/$v/objectbox-android-db-$v.pom" -o pom-db-$v.xml
  mkdir -p db-$v && unzip -q -o objectbox-android-db-$v.aar -d db-$v
done
sha256sum objectbox-android-db-*.aar

# minSdk、权限、16KB ELF 对齐
cat db-*/AndroidManifest.xml
readelf -lW db-5.4.2/jni/arm64-v8a/libobjectbox-jni.so | grep LOAD
readelf -lW db-6.0.0-rc/jni/x86_64/libobjectbox-jni.so | grep LOAD
# 预期：所有 LOAD align 为 0x4000；manifest minSdkVersion=21，无权限
```

sha256：`objectbox-android-db-5.4.2.aar` = `fcda54e5e91f6fb70dcc83d1c2595552bc198c08cadfe4f7f287bb415912348a`；`objectbox-android-db-6.0.0-rc.aar` = `e64cdafff3701d538e6950d35634ad216b71fa9344deb17eea4025e00b9b0735`。

### 6.2 JVM 实测复现

```sh
cd /home/umr/.cache/hgo-compare/objectbox/jvm-test
# 5.4.2
mvn -q -Dobjectbox.version=5.4.2 dependency:build-classpath -Dmdep.outputFile=cp5.txt
javac -d out5 -cp "$(cat cp5.txt)" -processorpath "$(cat cp5.txt)" \
  -Aobjectbox.modelPath="$PWD/objectbox-model-5.json" \
  src/main/java/obtest/Doc.java src/main/java/obtest/Main.java
java -cp "out5:$(cat cp5.txt)" obtest.Main "$PWD/db5" 5.4.2 | tee result-5.4.2.txt

# 6.0.0-rc（Main、线程快照 Probe8、更新删除 Probe9、过滤上限 MainV6Extra）
mvn -q -Dobjectbox.version=6.0.0-rc dependency:build-classpath -Dmdep.outputFile=cp6.txt
javac -d out6 -cp "$(cat cp6.txt)" -processorpath "$(cat cp6.txt)" \
  -Aobjectbox.modelPath="$PWD/objectbox-model-6.json" \
  src/main/java/obtest/Doc.java src/main/java/obtest/Main.java
java -cp "out6:$(cat cp6.txt)" obtest.Main "$PWD/db6" 6.0.0-rc | tee result-6.0.0-rc.txt
javac -d out6 -cp "out6:$(cat cp6.txt)" src/main/java/obtest/MainV6Extra.java
rm -rf dbv6extra && java -cp "out6:$(cat cp6.txt)" obtest.MainV6Extra "$PWD/dbv6extra"
# 同线程快照：把 out6/cp6 换为 out5/cp5 即可复现 5.4.2
javac -d out6 -cp "out6:$(cat cp6.txt)" src/main/java/obtest/Probe8.java
rm -rf dbp8-6 && java -cp "out6:$(cat cp6.txt)" obtest.Probe8 "$PWD/dbp8-6"
# 显式读写事务下更新/删除（两个版本分别运行）
javac -d out6 -cp "out6:$(cat cp6.txt)" src/main/java/obtest/Probe9.java
rm -rf dbp9-6 && java -cp "out6:$(cat cp6.txt)" obtest.Probe9 "$PWD/dbp9-6" v6
```

`Main`/`MainV6Extra` 实测输出摘录保存在 `/home/umr/.cache/hgo-compare/objectbox/jvm-test/result-5.4.2.txt` 与 `result-6.0.0-rc.txt`（后者为过滤修复结果；上限实验与线程/更新删除实验见对应 Probe 源文件与运行输出）。若更换数据目录，注意本机 `tmpfs` 上运行 ObjectBox 5.4.2 LMDB 曾出现 SIGBUS，本次全部使用 btrfs 下的目录。

### 6.3 官方来源

- 文档：[On-Device Vector Search](https://docs.objectbox.io/on-device-vector-search.md)、[Queries](https://docs.objectbox.io/queries.md)、[Transactions](https://docs.objectbox.io/transactions.md)、[Relations](https://docs.objectbox.io/relations.md)、[Kotlin Support](https://docs.objectbox.io/kotlin-support.md)、[Android Local Unit Tests](https://docs.objectbox.io/android/android-local-unit-tests.md)、[App Bundle / split APK](https://docs.objectbox.io/android/app-bundle-and-split-apk.md)、[FAQ](https://docs.objectbox.io/faq.md)（含 [license-pricing](https://objectbox.io/faq/#license-pricing)）
- GitHub：[objectbox-java Releases](https://github.com/objectbox/objectbox-java/releases)、[V6.0.0-rc](https://github.com/objectbox/objectbox-java/releases/tag/V6.0.0-rc)、[V5.4.2](https://github.com/objectbox/objectbox-java/releases/tag/V5.4.2)、[#1178](https://github.com/objectbox/objectbox-java/issues/1178)、[#1212](https://github.com/objectbox/objectbox-java/issues/1212)、[objectbox-java-generator (AGPL-3.0)](https://github.com/objectbox/objectbox-java-generator)
- 许可：[ObjectBox Binary Licence Agreement](https://objectbox.io/0209-ob-binary-license/)；Maven POM：`https://repo1.maven.org/maven2/io/objectbox/objectbox-android-db/5.4.2/objectbox-android-db-5.4.2.pom`（6.0.0-rc 同路径）
- 本地源码依据：`/home/umr/.cache/hgo-compare/objectbox/src6/io/objectbox/annotation/HnswIndex.java`、`VectorDistanceType.java`、`HnswFlags.java`、`Index.java`、`Unique.java`、`Property.java`，`src5` 对应 5.4.2；`jvm-test/src/main/java/obtest/*.java`。
