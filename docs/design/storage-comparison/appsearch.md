# AndroidX AppSearch LocalStorage 1.1.0 核实报告

核查日期：2026-12-19。范围仅限 `androidx.appsearch:appsearch:1.1.0` + `androidx.appsearch:appsearch-local-storage:1.1.0` 的本地存储后端；不含 PlatformStorage、PlayServicesStorage，也不把 1.2.0 alpha 列入选型。本文区分“本次实测”（制品、ELF、最小 APK 构建）、“源码/官方文档证据”和“推断”；另转引同目录独立探针 [appsearch-probe.md](appsearch-probe.md) 的模拟器结果，标明非本次重复运行。

## 1. 关键结论

| 维度 | 结论 |
|---|---|
| 发布状态 | 1.1.0 是当前稳定版，2025-07-02 发布；截至 2026-08-26 最新 alpha 为 1.2.0-alpha02，1.2 尚无稳定版（[发布页](https://developer.android.com/jetpack/androidx/releases/appsearch#1.1.0)）。 |
| 离线与 ABI | LocalStorage AAR 自带 native `libicing.so`，含 `arm64-v8a`、`x86_64`（另含 32 位）；只依赖系统 `liblog/libz/libm/libdl/libc`，不依赖 Google Play 服务或网络。manifest 无额外权限/组件。 |
| minSdk / 构建门槛 | AAR manifest `minSdkVersion=21`；AAR metadata 要求 `minCompileSdk=36`、AGP `>=8.9.1`（[AAR](https://dl.google.com/dl/android/maven2/androidx/appsearch/appsearch-local-storage/1.1.0/appsearch-local-storage-1.1.0.aar)）。Hermes Go 当前 minSdk 26、Flutter 默认 compileSdk 36、AGP 9.1.0，满足。 |
| 16 KB 页 | AAR 内四个 ABI 的 `libicing.so` 所有 `LOAD` 段均按 `0x4000`（16 KiB）对齐，NDK r27 构建；最小 APK 的 `zipalign -c -P 16` 通过。**实测为静态 ELF/APK 检查，未在 16 KB 真机上运行。** |
| 768 维外部向量 | `EmbeddingVector(float[], modelSignature)` 可存外部生成向量；1.1.0 未发现固定 768 维上限，仅拒绝空数组；Icing 以 `(dimension, modelSignature)` 为索引键。768 维实测由同目录探针在 x86_64 模拟器以 100,000 条验证。**库本身不校验零向量、NaN/Inf 或同空间维度冲突，须应用层校验。** |
| 检索算法 | 1.1.0 只有 `INDEXING_TYPE_SIMILARITY`：官方明示 **100% 准确但线性时间复杂度**，无 ANN；支持 cosine（默认）、dot、euclidean。ANN 是 1.2.0-alpha02 的新实验枚举，不属于 1.1.0。 |
| 大规模陷阱 | 1.1.0 未覆盖 Icing 的 `num_to_score` 默认值 30,000；宽范围语义查询匹配超过 30,000 个文档时只评分/排序最新约 30,000 个候选，旧文档会漏召回。同目录 100,000 条探针中自匹配失败，直到收紧 `semanticSearch` 分数阈值使候选集低于上限才恢复。1.1.0 无公开 setter。 |
| 时间/来源预过滤 | 可用 namespace/schema/documentId 过滤，时间用 `Long` 范围索引 + 数值查询（需启用 `NUMERIC_SEARCH`）。但向量迭代器先对同一 `(dimension, modelSignature)` 的命中打分，再与过滤条件求交；**过滤限制结果，不会做向量候选剪枝**。要跳过整个数据域，推断需按来源拆成独立数据库并避免全局搜索。 |
| 全文 | 支持结构化文档全文检索、布尔/属性限定/数值/verbatim；普通词用 ICU 分词（含中文词典分词），没有任意子串 LIKE、SQL 式 JOIN 或跨文档聚合查询。通知文本若入全文索引，会完整保存在应用私有文件中，须与“只存引用”的多媒体文档分开建库。 |
| 跨文档关联 | 仅支持父文档 `this.qualifiedId()` 等于子文档某个字符串属性的 Join；子属性必须标 `JOINABLE_VALUE_TYPE_QUALIFIED_ID` 且不能是 repeated；默认每条父结果最多返回 10 条子结果（只限制返回数，不限制参与打分的子文档）。不支持借 Join 做级联删除；`removeAsync(query, spec)` 明确拒绝带 `JoinSpec` 的 `SearchSpec`。 |
| 更新/删除 | 同 namespace+id 的 `put` 是整文档覆盖，无字段级更新/版本号；删除按 ID 批量或按查询，未命中逐项返回 `RESULT_NOT_FOUND`；删除是逻辑删除，磁盘回收依赖后续 optimize。1.1.0 删除传播被禁用，父子关联须应用层显式清理。 |
| 许可与维护 | `appsearch`、`appsearch-local-storage` 为 Apache-2.0，`appsearch-external-protobuf` 为 BSD-3-Clause；Icing native 源码为 Apache-2.0。仍在维护，但 1.1.0 已稳定一年半、1.2 仍 alpha；落地需按 `THIRD_PARTY_NOTICES` 流程补齐直接及传递依赖声明。 |
| APK 增量（实测） | 最小 R8 release APK（minSdk 26、target 36、legacy packaging、仅目标 ABI）：arm64 基线 15,474 B → 1,443,118 B，**增量 +1,427,644 B ≈ 1.36 MiB**；x86_64 增量 **+1,525,685 B ≈ 1.46 MiB**。其中压缩后的 `libicing.so` 为 1.37/1.47 MiB，最小示例 DEX 仅约 23 KB（压缩后）。 |

**选型倾向**：适合小规模（候选命中远低于 30,000）的本地结构化/全文/语义混合原型，以及利用原生 ABI 和 16 KB 对齐的场景；若要求全库无上限 top-K、可预测时延、复杂过滤/排除 ID、跨文档级联一致性，则 1.1.0 LocalStorage 不够，需应用层分片/补偿或自建向量索引。

## 2. 官方制品与静态实测

下载自 Google Maven（2026-12-19）：

- `appsearch-1.1.0.aar`：354,181 B，SHA-256 `4fe4effbbc71a701e81a287d7420e10a1c264a62397976fe1e4db5b0351e736f`
- `appsearch-local-storage-1.1.0.aar`：6,590,915 B，SHA-256 `1aacdcc0296689934e5b924e7a4ff463b49ddb70009f4d9faf29d8a0249082a1`
- 源码包 `appsearch-1.1.0-sources.jar`、`appsearch-local-storage-1.1.0-sources.jar` 仅用于核对公开源码；POM 声明直接依赖 `androidx.core`、`annotation`、`collection`、`concurrent-futures`、`jspecify`、`listenablefuture` 等。

LocalStorage AAR 解包（实测）：

| 文件 | 大小（未压缩） | 说明 |
|---|---:|---|
| `jni/arm64-v8a/libicing.so` | 3,569,224 B | AArch64，NDK r27，stripped；SHA-256 `9218c897514b54140989865236a2e4f51cfc95a65f0fc1bb33d27ac5eddcfa5c` |
| `jni/x86_64/libicing.so` | 3,772,952 B | x86-64，NDK r27，stripped；SHA-256 `922766771bf19d9d98d9d8b59c5588060b312b7f08013ebbc3c940b63fc3e181` |
| `jni/armeabi-v7a/libicing.so` | 2,323,832 B | ELF `LOAD` 对齐同样为 `0x4000` |
| `jni/x86/libicing.so` | 3,912,600 B | ELF `LOAD` 对齐同样为 `0x4000` |
| `classes.jar` / `libs/repackaged.jar` | 253,637 B / 897,898 B | AppSearch 适配层与 Icing Java/proto 代码（含 `BreakIteratorBatcher`） |

- `libicing.so` 的 `DT_NEEDED` 仅 `liblog.so`、`libz.so`、`libm.so`、`libdl.so`、`libc.so`，无第三方运行时 `.so` 依赖。
- 16 KB 对齐实测：四个 `.so` 的所有 `PT_LOAD` 段 `p_align=0x4000`；`file` 显示 “built by NDK r27 (12077973)”。
- 官方文档说明 LocalStorage “stores data locally in the app's storage space using a bundled version of the search native library”，且 LocalStorage 的 GlobalSearchSession 也**不能跨应用搜索**（[LocalStorage API](https://developer.android.com/reference/androidx/appsearch/localstorage/LocalStorage)）。
- 数据路径由 `JetpackAppSearchEnvironment.getAppSearchDir` 固定为 `context.filesDir/appsearch`（源码包 `JetpackAppSearchEnvironment.java`），不是调用方可任选路径；`LocalStorage.SearchContext.Builder(context, databaseName)` 选择数据库名，不同数据库名逻辑隔离。
- 同一 `LocalStorage` 初始化时创建 cached thread pool；文档说明查询多线程、写变更单线程（[LocalStorage API](https://developer.android.com/reference/androidx/appsearch/localstorage/LocalStorage)）。

## 3. 768 维外部向量与检索算法

### 3.1 存储与维度

- `EmbeddingVector(float[] values, String modelSignature)` 只检查 `values` 非空；`AppSearchSchema.EmbeddingPropertyConfig` 需显式设 `INDEXING_TYPE_SIMILARITY`（默认是 `NONE`，不设就不会被语义检索索引）。见 [EmbeddingVector](https://developer.android.com/reference/androidx/appsearch/app/EmbeddingVector)、[EmbeddingPropertyConfig](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSchema.EmbeddingPropertyConfig)。
- Icing 源码以 `(dimension, model_signature)` 组成 posting-list key，向量维度取数组长度，仅在维度为 0 时报错；未找到 768 的固定上限（[embedding-index.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/index/embed/embedding-index.cc)）。因此 768 维可用，其他维度也可用；**不同维度/模型签名不会相互命中**。
- 原始 float32 768 维约 3,072 B/条；8-bit 量化（`QUANTIZATION_TYPE_8_BIT`，1.1.0 中为 `@ExperimentalAppSearchApi`）只存约 768 B 加量化参数，但可能有召回损失，且 1.1.0 没有预量化输入 API（预量化是 1.2.0-alpha02 新增）。本次未启用或测量量化。
- 同目录探针实测（非本次重跑）：Android 36 Google APIs x86_64 模拟器，空数据库写入 100,000 条 768 维随机 float32 向量（`EmbeddingVector(values, "v1")`，不量化），完成后 `run-as ... du -sk files` 为 599,576 KiB。该数字是应用 files 目录口径，含索引与文件开销；不能直接当精确净占用，也说明 100,000 × 3,072 B ≈ 307 MB 原始向量之外还有明显索引/日志开销。

### 3.2 检索算法与 30,000 上限

- 官方 `EmbeddingPropertyConfig.INDEXING_TYPE_SIMILARITY` 文档：“The index offers 100% accuracy, but has linear time complexity based on the number of embedding vectors within the index.”（[API](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSchema.EmbeddingPropertyConfig)）。即 1.1.0 为**精确/全量线性扫描**，没有 ANN 加速；1.2.0-alpha02 才出现 `INDEXING_TYPE_APPROXIMATE_NEAREST_NEIGHBOR` 与 `setEmbeddingQueryProbeCount`。
- 查询通过表达式 `semanticSearch(getEmbeddingParameter(0), low, high, "COSINE")` 调用，`SearchSpec.Builder.addEmbeddingParameters(...)` 传查询向量，默认 metric 为 cosine；用 `setRankingStrategy("max(this.matchedSemanticScores(getEmbeddingParameter(0), \"COSINE\"))")` 按相似度排序（[SearchSpec](https://developer.android.com/reference/androidx/appsearch/app/SearchSpec)、[AppSearchSession.search](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSession)）。
- **重大限制**：Icing `ResultSpecProto.num_to_score` 默认 30,000，表示最多评分/排序的命中数；AppSearch 1.1.0 的 `SearchSpecToProtoConverter` 未覆盖该值，`SearchSpec` 也无公开 setter（[search.proto](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/proto/icing/proto/search.proto)、源码包）。同目录探针在 100,000 条数据上验证：查询 ID 102 的自匹配向量，无过滤时第一名是 ID 85499（分数 0.149），ID 102 未进入结果；附加 `t >= 100 t < 200` 或收紧最低分到 0.2 后恢复 ID 102（分数 1.000）。阈值 `t < 30102` 时通过、`t < 30103` 时失败，与从最新 doc id 倒序计数的 30,000 截断一致。收紧阈值可能漏召回，不能当作无损修复。
- 探针查询时延（同目录实测，仅 x86_64 模拟器、非 ARM64）：1,000 条约 6.7–13.3 ms；10,000 条约 19.2–22.2 ms；10,000 条附加 namespace/时间过滤约 17.9–18.4 ms。线性增长与源码线性扫描一致。

### 3.3 时间与来源预过滤

- 来源：`SearchSpec.Builder.addFilterNamespaces`、`addFilterSchemas`，以及实验性的 `addFilterDocumentIds`（白名单，不能排除 ID）可用。按来源建不同 namespace 或数据库可限制结果；应用层 M03 的 `excludeIds` 需自行在结果页上跳过并继续翻页。
- 时间：把 `sourceTime` 建为 `LongPropertyConfig` 的 `INDEXING_TYPE_RANGE`，在 `SearchSpec.Builder` 启用 `setNumericSearchEnabled(true)`，查询表达式写 `sourceTime >= from AND sourceTime < to`（[SearchSpec](https://developer.android.com/reference/androidx/appsearch/app/SearchSpec)、[LongPropertyConfig](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSchema.LongPropertyConfig)）。缺失 `sourceTime` 的文档不应被当成 0 或索引时间；可选 long 属性不写即可表达缺失，但应用层需明确缺失语义。同目录探针已验证 namespace 与 `t` 范围查询能限制返回集合。
- **不是向量预过滤**：Icing `DocHitInfoIteratorEmbedding::AdvanceToNextUnfilteredDocument` 先遍历 posting list 并对命中打分，再交给上层过滤求交（[doc-hit-info-iterator-embedding.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/index/embed/doc-hit-info-iterator-embedding.cc)）。因此过滤能保证结果正确，但不会把线性向量扫描缩小到过滤后的候选集；探针 10,000 条加过滤后的时延也未下降。按来源拆独立数据库并只打开该数据库，是**推断**可能减少扫描范围的做法，未在本次实测。
- `addFilterProperties` 是限制搜索可匹配的属性路径，不是按属性值预过滤，且是否可用需查 `Features`。

## 4. 全文与跨文档关联限制

- 全文索引属性需设置 `StringPropertyConfig` 的 `INDEXING_TYPE_EXACT_TERMS` 或 `INDEXING_TYPE_PREFIXES` 与 tokenizer；默认 `INDEXING_TYPE_NONE` 不索引。tokenizer 有 `PLAIN`、`VERBATIM`、`RFC822`（`VERBATIM`/`RFC822` 需检查功能支持；LocalStorage 1.1.0 `FeaturesImpl` 返回支持）。
- 本地 AAR 中 Icing 的 `BreakIteratorBatcher` 使用 `java.text.BreakIterator.getWordInstance(Locale)`；Icing 的 ICU 分词测试包含中文/日文/泰文等 CJKT 样例（[icu-language-segmenter_test.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/tokenization/icu/icu-language-segmenter_test.cc)）。普通文本可按 ICU 词边界分词，但查询是 token 匹配（默认多词 AND），没有任意子串匹配、模糊拼写、短语邻近排序或正则；`PREFIXES` 也只匹配 token 前缀。用户输入应通过 `getSearchStringParameter(0)` 参数化避免把查询操作符注入（[SearchSpec.query 文档 / SearchSpec API](https://developer.android.com/reference/androidx/appsearch/app/SearchSpec)）。
- 每个文档最多 64 个索引属性（LocalStorage `FeaturesImpl.getMaxIndexedProperties()=64`）；Schema 必须预先定义，`GenericDocument` 是强类型字段模型，不是任意 JSON 文档库。字段/模式不兼容变更时须提供 `Migrator` 或设 `forceOverride`（会删除不兼容文档，见 [SetSchemaRequest / Migrator](https://developer.android.com/reference/androidx/appsearch/app/Migrator)）。
- 跨文档关联：只有 `JoinSpec` 的“父文档 qualifiedId → 子文档某属性”等值关联，子属性必须是 `JOINABLE_VALUE_TYPE_QUALIFIED_ID` 且非 repeated（`AppSearchSchema.build` 会拒绝 repeated；[JoinSpec](https://developer.android.com/reference/androidx/appsearch/app/JoinSpec)、[AppSearchSchema](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSchema)）。默认 `maxJoinedResultCount=10`，注释明确它不限制参与聚合打分的子文档数量；没有 SQL 式任意多表/多对多查询，也没有 `GROUP BY` 聚合（仅支持结果分组限流）。
- 删除传播在 1.1.0 不可用：`FeaturesImpl` 对 `SCHEMA_STRING_PROPERTY_CONFIG_DELETE_PROPAGATION_TYPE_PROPAGATE_FROM` 返回 `false`，1.1.0-beta01 发布说明也称禁用了实验性删除传播。删除父文档不会自动删子文档，应用层必须显式清理；`removeAsync(query, SearchSpec)` 遇 `JoinSpec` 会抛 `IllegalArgumentException`。同目录探针单独验证了 `Attendee.eventRef` 指向 `Event` qualifiedId 的关联数量随引用改写/删除从 1 变 0。

## 5. 更新、删除与磁盘回收

- **更新**：同 namespace/id 再次 `put` 整文档覆盖，非局部 patch（[GenericDocument.Builder](https://developer.android.com/reference/androidx/appsearch/app/GenericDocument.Builder)）；应用层需自己读旧文档、合并不可变字段和 `createdAt` 等，并加版本/串行化避免并发写丢失。每次重新 `put` 创建新文档，TTL 从新的 `creationTimestampMillis` 起算；`setTtlMillis(0)` 是永久（默认），过期时间为 `creationTimestamp + ttl`（[GenericDocument](https://developer.android.com/reference/androidx/appsearch/app/GenericDocument)）。
- **删除**：`removeAsync(RemoveByDocumentIdRequest)` 或 `removeAsync(query, SearchSpec)`；按 ID 删除未命中项在 `AppSearchBatchResult` 中逐项返回 `RESULT_NOT_FOUND`；按查询删除空查询可匹配指定 filters 下的全部文档，但不接受 JoinSpec（[AppSearchSession](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSession)）。逻辑删除后，磁盘空间在数量/字节阈值或后续 optimize 时才真正回收；1.1.0 LocalStorage 在初始化和变更后自动检查 optimize，没有独立公开的“立即压缩”接口给普通调用方（源码包）。
- **批量原子性**：`putAsync` 返回 `AppSearchBatchResult`，成功与失败按 ID 分列（[AppSearchBatchResult](https://developer.android.com/reference/androidx/appsearch/app/AppSearchBatchResult)），不能假定单次批量写入失败会整体回滚；批量前应完成所有应用层校验，并对部分失败做补偿/重试。
- **统计**：`getStorageInfoAsync().getSizeBytes()` 是估算大小，`getAliveDocumentsCount()` 不含过期/已删除；M03 的 `storageBytes` 只能以该估算值或应用目录口径呈现，不能当独立文件精确值。
- LocalStorage 不执行系统多应用共享；应用卸载/清除数据会删掉 `filesDir/appsearch`。Hermes Go manifest 已设 `allowBackup=false`，不会把该目录纳入 Auto Backup（但用户/系统清除数据仍会清空索引，应用要能重建）。

## 6. APK 增量可测值（本次实测）

在 `/home/umr/.cache/hgo-compare/appsearch/apk-measure` 建了不引用 Hermes Go 的最小 Android 工程：AGP 9.1.0、Gradle 9.9.3、JDK 17、`compileSdk=36`、`targetSdk=36`、`minSdk=26`、release 开启 R8、`jniLibs.useLegacyPackaging=true`（与仓库一致）、只打包目标 ABI。flavor `appsearch` 引用 `LocalStorage`/`Schema`/`SearchSpec`/`EmbeddingVector`/`GenericDocument` 等 API，`base` 为空 Activity。结果：

| 变体 | APK 大小 | 对比基线增量 | `classes.dex` 未压缩/压缩 | `libicing.so` 未压缩/压缩 |
|---|---:|---:|---:|---:|
| arm64 base | 15,474 B | — | 1,064 / 630 B | — |
| arm64 appsearch | 1,443,118 B | **+1,427,644 B（1.36 MiB）** | 49,444 / 22,773 B | 3,569,224 / 1,368,964 B |
| x86_64 base | 15,474 B | — | 1,064 / 630 B | — |
| x86_64 appsearch | 1,541,159 B | **+1,525,685 B（1.46 MiB）** | 49,444 / 22,773 B | 3,772,952 / 1,467,010 B |

- 上表为 unsigned release APK；真实 Hermes Go 已有自己的资源、DEX 与 Flutter 引擎，增量主要来自 `libicing.so` + 保留的 AppSearch/Icing Java 类，通常接近上述数字，但最终应直接对比工程实际 APK。未声明网络权限的最小 APK 未运行；运行行为转引同目录探针。
- legacy packaging 下 `.so` 在 APK 内是 deflate 压缩、安装时解压，因此下载增量约等于压缩后大小；设备安装占用还会增加解压后的 native 库大小（约 3.4/3.6 MiB，另加 DEX/优化产物）。
- `zipalign -c -P 16 -v 4` 对两个 appsearch APK 均返回 `Verification successful`；如后续改为 uncompressed `.so`，仍需确保 zip 内 16 KB 对齐（AGP 新版本默认处理，但应保留校验）。

## 7. Hermes Go 应用层须写什么

这里只列与存储契约相关的应用层工作，不涉及兴趣业务模块或新增需求：

1. **依赖与构建**：在 `app/android/app/build.gradle.kts` 加 `androidx.appsearch:appsearch:1.1.0` 与 `androidx.appsearch:appsearch-local-storage:1.1.0`。官方指南对 `@Document` 注解类还要求 `annotationProcessor`/`kapt` 引入 `appsearch-compiler`（[指南](https://developer.android.com/develop/ui/views/search/appsearch)）；若不想给现有工程加注解处理器，可用 `GenericDocument.Builder` + 手写 `AppSearchSchema`（本次最小工程已验证此路径可编译）。minSdk/compileSdk/AGP 已满足；注意升级到 1.2 之前需重新评估 ANN/API 变更。
2. **会话与生命周期适配**：把 M03 现有的“显式数据库文件路径”适配为 `LocalStorage.SearchContext.Builder(context, databaseName).setWorkerExecutor(...)` + `createSearchSessionAsync`（数据目录固定在 `filesDir/appsearch`，不能任选文件路径）。首次打开必须先 `setSchemaAsync`，文档更新/模式变更用 schema version + `Migrator`（或明确接受 `forceOverride` 删除旧文档）；session/executor 的关闭由插件或调用方管理，不能把内部默认 executor 强制 `shutdownNow()`。现有 Flutter 侧通过 `MethodChannel` 访问原生模块时，需补 Android 侧 adapter，把 `Context`、协程/回调、`ListenableFuture` 和批量错误映射为既有接口。
3. **Schema 与数据边界**：为向量记录定义独立 schema（如 `spaceId/sourceType/sourceId/modality`、`startMs/endMs/sourceTime/createdAt/updatedAt` 和 embedding property），并将 `sourceTime` 设为 range 索引、embedding 设为 `INDEXING_TYPE_SIMILARITY`；若要多向量空间共存，用 `modelSignature` 编码 `spaceId`/模型版本/预处理版本并保证查询向量与文档向量同签名同维度，同时仍保留 `spaceId` 字段做二次约束。多媒体/日历/联系人只存引用和索引字段，不要把标题/号码/帧/转写写入 AppSearch 文档；通知历史若需要全文检索，另用独立数据库/schema，且明确这会持久化通知正文，与“仅存向量”的多媒体库隔离。
4. **写入校验与一致性**：AppSearch 不拒绝空以外的非法数值或同空间维度冲突，M03 的 `VectorRules` 校验（非空、有限、非零、维度一致、过滤条件合法）必须在调用 `putAsync` 前完成，必要时按契约做 L2 归一化。upsert 是整文档替换：需要读旧记录合并 `createdAt`/未变字段，并在应用层串行化或加 revision 检查；`upsertBatch` 不能依赖原生事务回滚，要处理 `AppSearchBatchResult.getFailures()` 的逐项失败和补偿。删除父/子记录要显式分别删除（1.1.0 无删除传播），清空向量库不删除系统原件或通知历史之外的源数据。
5. **查询与结果契约**：把 `VectorQuery` 编译为 `SearchSpec` + 查询表达式：`semanticSearch(getEmbeddingParameter(0), minScore, 1.01, "COSINE")`、按 `max(this.matchedSemanticScores(...))` 降序、`setNumericSearchEnabled(true)` 做 `sourceTime` 范围、namespace/schema 表达来源过滤；用户关键词用 `getSearchStringParameter` 参数化。AppSearch 没有原生 `excludeIds`（`addFilterDocumentIds` 是包含白名单），需要翻页跳过 `excludeIds`、失效引用（M10）并用物品/有效结果计数直到 K 或耗尽；注意不要用无界分数范围跨越 30,000 命中上限，必要时按来源拆库或限制候选域，并如实报告存储/索引统计的估算口径。
6. **结果与错误**：读取 `SearchResult.getRankingSignal()`（或开启实验性 `EmbeddingMatchInfo`）作为相似度分数，返回文档元数据与命中证据；把 `AppSearchException`、`RESULT_NOT_FOUND/OUT_OF_SPACE/INVALID_ARGUMENT` 和批量失败区分为可重试/参数/缺记录/权限/空间不足，不把向量、通知正文或查询原文写进日志。开启 `@RequiresFeature` 检查（如数值搜索、嵌入匹配信息）以应对不同后端或以后版本切换。
7. **许可维护**：若最终引入，按 `THIRD_PARTY_NOTICES.md` 补 `appsearch`/`appsearch-local-storage` Apache-2.0、`appsearch-external-protobuf` BSD-3-Clause 以及传递依赖声明；不把 Icing 源码或 native 二进制替换成不兼容构建。保持 `androidx.appsearch` 各制品版本一致（atomic group），并记录当前 1.1.0 到 1.2 alpha 的升级观察项（尤其 ANN 与预量化）。

## 8. 证据链接与复现命令

### 8.1 官方来源

- 发布说明与版本状态：[AppSearch releases](https://developer.android.com/jetpack/androidx/releases/appsearch#1.1.0)（本机直连 `developer.android.com` 超时，使用官方镜像 `https://developer.android.google.cn/jetpack/androidx/releases/appsearch?hl=en` 读取同一内容）。
- 使用指南与配置：[Use AppSearch](https://developer.android.com/develop/ui/views/search/appsearch)。
- API 参考：[LocalStorage](https://developer.android.com/reference/androidx/appsearch/localstorage/LocalStorage)、[EmbeddingVector](https://developer.android.com/reference/androidx/appsearch/app/EmbeddingVector)、[EmbeddingPropertyConfig](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSchema.EmbeddingPropertyConfig)、[SearchSpec](https://developer.android.com/reference/androidx/appsearch/app/SearchSpec)、[AppSearchSession](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSession)、[JoinSpec](https://developer.android.com/reference/androidx/appsearch/app/JoinSpec)、[AppSearchSchema](https://developer.android.com/reference/androidx/appsearch/app/AppSearchSchema)、[GenericDocument](https://developer.android.com/reference/androidx/appsearch/app/GenericDocument)、[Features](https://developer.android.com/reference/androidx/appsearch/app/Features)。
- 制品：[appsearch-local-storage AAR](https://dl.google.com/dl/android/maven2/androidx/appsearch/appsearch-local-storage/1.1.0/appsearch-local-storage-1.1.0.aar)、[POM](https://dl.google.com/dl/android/maven2/androidx/appsearch/appsearch-local-storage/1.1.0/appsearch-local-storage-1.1.0.pom)、[sources](https://dl.google.com/dl/android/maven2/androidx/appsearch/appsearch-local-storage/1.1.0/appsearch-local-storage-1.1.0-sources.jar)；[appsearch AAR](https://dl.google.com/dl/android/maven2/androidx/appsearch/appsearch/1.1.0/appsearch-1.1.0.aar)。
- Icing 源码（AOSP）：[embedding-index.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/index/embed/embedding-index.cc)、[doc-hit-info-iterator-embedding.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/index/embed/doc-hit-info-iterator-embedding.cc)、[search.proto](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/proto/icing/proto/search.proto)、[icu-language-segmenter_test.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/tokenization/icu/icu-language-segmenter_test.cc)、[qualified-id-join-indexing-handler.cc](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/icing/join/qualified-id-join-indexing-handler.cc)。
- 同目录独立探针：[appsearch-probe.md](appsearch-probe.md)（本次未重复运行；其数据用于“100,000 条 768 维、30,000 截断、时延、关联行为”的外部实测证据）。

### 8.2 本地复现

```bash
# 1) 拉取并校验 1.1.0 制品（目录可替换为任意临时目录）
mkdir -p /home/umr/.cache/hgo-compare/appsearch/maven && cd /home/umr/.cache/hgo-compare/appsearch
base=https://dl.google.com/dl/android/maven2/androidx/appsearch
for a in appsearch appsearch-local-storage appsearch-builtin-types appsearch-external-protobuf; do
  for ext in pom aar; do
    curl -L -sS "$base/$a/1.1.0/$a-1.1.0.$ext" -o "maven/$a-1.1.0.$ext"
  done
  curl -L -sS "$base/$a/1.1.0/$a-1.1.0-sources.jar" -o "maven/$a-1.1.0-sources.jar"
done
sha256sum maven/appsearch-1.1.0.aar maven/appsearch-local-storage-1.1.0.aar

# 2) 解包核对 minSdk、metadata、4 个 ABI 与 16KB ELF 对齐
unzip -q -o maven/appsearch-local-storage-1.1.0.aar -d unzip/local
cat unzip/local/AndroidManifest.xml unzip/local/META-INF/com/android/build/gradle/aar-metadata.properties
for f in unzip/local/jni/*/*.so; do
  echo "== $f"; file "$f"
  readelf -lW "$f" | awk '/LOAD/{print $NF}'
  readelf -d "$f" | grep NEEDED
done
unzip -l maven/appsearch-local-storage-1.1.0.aar

# 3) 最小 APK 增量（缓存工程已生成；也可按该目录 build.gradle.kts 复制重建）
gradle -p /home/umr/.cache/hgo-compare/appsearch/apk-measure \
  :app:assembleArm64BaseRelease :app:assembleArm64AppsearchRelease \
  :app:assembleX64BaseRelease :app:assembleX64AppsearchRelease --offline
python3 - <<'PY'
import glob, os, zipfile
for p in sorted(glob.glob('/home/umr/.cache/hgo-compare/appsearch/apk-measure/app/build/outputs/apk/**/*.apk', recursive=True)):
    if '/intermediates/' in p: continue
    z = zipfile.ZipFile(p)
    print(os.path.getsize(p), p)
    for i in z.infolist():
        if i.filename.endswith('.so') or 'classes' in i.filename:
            print(' ', i.filename, i.file_size, i.compress_size, 'method', i.compress_type)
PY
for apk in /home/umr/.cache/hgo-compare/appsearch/apk-measure/app/build/outputs/apk/*/release/*.apk; do
  /opt/android-sdk/build-tools/36.0.0/zipalign -c -P 16 -v 4 "$apk" | tail -1
done
```

说明：本次最小工程位于缓存目录 `/home/umr/.cache/hgo-compare/appsearch/apk-measure`，没有修改 Hermes Go 的依赖或构建文件；未占用 adb/模拟器，也未改项目其他文件。100,000 条实测来自同目录探针文件，不是本次重新运行。实际 ARM64 运行性能、中文通知检索质量、长时内存/耗电、Hermes Go 集成后的完整 APK 增量和真机 16 KB 页运行仍未验证。
