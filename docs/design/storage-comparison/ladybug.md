# LadybugDB Java/Android 存储候选核查

2026-12-19。独立核查：下载 Maven JAR、检查 ELF/字节码、在 Linux x86_64 用官方 CLI 与官方 vector 扩展做最小实测；未占用 adb/模拟器，未改项目依赖，未做 Android 真机/模拟器运行。

## 关键决策点

- **官方没有实际分发 Android Java 绑定。** Maven 最新 `com.ladybugdb:lbug:0.23.0` 的 JAR 只有 linux_amd64、linux_arm64、osx_arm64、windows_amd64 四个原生库，没有 `android_arm64` 或 `android_amd64`。`Native.java` 在 Android 上会查找 `/liblbug_java_native.so_android_arm64` 并抛 `IOException`。
- **文档与制品矛盾。** 官方文档声称 Java API 支持 Android ARMv8-A、原生库目标 API 21；但官方 Android 示例、CI 只验证配置类/Activity 启动，**不打开数据库**，PR #8 明说 Android 原生库尚未进入发布构建。示例实际用 `minSdk 26`，且 `Native.java` 使用 API 26 才有的 `java.nio.file.Files`。
- **不能直接加 Maven 依赖即用；要自己维护 NDK 构建。** 源码有 `ANDROID_ABI` 分支，且扩展配置在 Android 构建时静态链接 `fts/json/vector/algo`，可做到离线内置向量与 FTS；但这是自建/自维护路径，不是官方发布物。历史上 2025-04 的提交只编译并重命名了 ARMv8-A（arm64-v8a）产物，当前发布流程已不包含 Android job；x86_64 无任何官方承诺。
- **内核功能方向匹配，但不是免验证选型。** 768 维外部向量、来源/时间预过滤（projected graph）、Cypher 图查询、更新删除都有机制；FTS 是独立 BM25 索引，**没有文档化的预过滤参数**；向量更新/删除按“删旧插新”维护，写多后会残留失效 HNSW 边，需定期重建索引。近邻结果还需显式 `ORDER BY distance`。
- **真实 APK 增量目前无法测出**，因为不存在 Android `.so`。可测的官方 JAR/原生库/依赖体积见下；须先自建 arm64-v8a 与 x86_64 的 16 KiB 兼容产物，再量 APK 增量、峰值内存和 10 万条 Recall@10。

## 1. 发布包、Java/Android 分发核查（实测）

- GitHub 最新 release 为 `v0.23.1`（2026-11-29），资产只有 CLI/动态/静态库的 linux aarch64/x86_64、osx arm64/x86_64、windows arm64/x86_64，**无 Android 包**。
- Maven Central metadata 最新版本 `0.23.0`（lastUpdated `2026-11-25`），尚无 `0.23.1`；`lbug-0.23.0.jar` 32,043,648 B，SHA-256 `b8620d4c75029800be3058a31669986936d32a9982ba64b6c4edfb8497657784`。
- JAR 内原生条目（实测）：`liblbug_java_native.so_linux_amd64`、`...so_linux_arm64`、`...so_osx_arm64`、`...so_windows_amd64`；**无 `so_android_*`**。Linux/ARM 库是 GNU/Linux ELF，动态依赖 `libssl.so.3`、`libcrypto.so.3`、`libc.so.6`，不能当作 Bionic Android 库加载。
- JAR 字节码 `major version 65`（Java 21）。`build.gradle` 与 POM 均要求 Java 21；而 `ladybug-java` README 仍写 Java 11+，已过期。
- `Native.java` 的静态初始化检测 Android 后拼接 `liblbug_java_native.so_android_<arm64|amd64>`；找不到资源仅在 catch 中打印堆栈，之后调用 native 方法会失败。另：CMake 在 Android 上仍把 `OS_NAME` 设为 `linux`，产出名是 `.so_linux_arm64`，需改名或改加载器才能对应；历史 CI 正是手工 `mv` 重命名。
- 官方 Android 例子的 CI/测试：`android-kotlin` workflow 在 API 35 x86_64 模拟器跑 instrumented test，但 [PR #8](https://github.com/LadybugDB/ladybug-java/pull/8) 明确说明 “Android native artifacts are not part of this repo's normal Java build yet”，测试只构造 `SystemConfig`、启动 Activity，不调用 `Database`。
- 历史提交 [acf3d4c6](https://github.com/LadybugDB/ladybug/commit/acf3d4c6)（2025-04-18）曾用自托管 runner + NDK `-DANDROID_ABI=arm64-v8a -DBUILD_JAVA=TRUE` 编 Android ARMv8-A，设置了 `JNI_VERSION_1_6` 并重命名产物，但只覆盖 arm64-v8a，且当前 `v0.23.1` 的 `java-workflow.yml`/`build-and-deploy.yml` 已无该 job。

### minSdk / 16 KiB / ABI

- **minSdk**：文档称原生二进制 targeting API 21；官方 Android 示例实际 `minSdk 26`；Hermes Go 现为 `minSdk 26`，且 `Native.java` 使用 `java.nio.file.Files`（Android API 26 才提供）。因此**实际最低按 26 评估**；若坚持 21 需改加载器/做 API desugaring 并实测。
- **ABI**：官方 Android 文档只提 ARMv8-A，历史构建只有 arm64-v8a；源码加载器虽能映射 `x86_64/amd64`，但**没有官方 x86_64 制品**。Hermes Go 同时有 `arm64` 和 `x64` flavor，两条都要自建并验证；否则 x64 构建会缺库。
- **16 KiB 页**：没有 Android 产物可测。作为对照，JAR 中 Linux arm64 ELF 的 LOAD 段对齐为 `0x10000`，Linux amd64 为 `0x1000`；它们是 glibc 库，**不能据此证明 Android 兼容**。自建时必须用 `llvm-readelf -l` 检查所有 LOAD 对齐（至少 4 KiB/16 KiB 目标）并在 16 KiB 设备/模拟器实测。
- **加载方式风险（推断，待 Android 实测）**：`Native.java` 把 `.so` 复制到临时文件再 `System.load(绝对路径)`；Android 10+ 对应用可写目录执行库有 SELinux/加载限制风险，且输出名不匹配。建议自建时改为打包 `jniLibs` 并用 `System.loadLibrary` 或由宿主按 `nativeLibraryDir` 加载，保持 JNI 库名与入口一致。

## 2. 离线内置向量与 FTS（文档/源码 + Linux 实测）

- **官方桌面发布物不内置**：实测 fresh `HOME` 下官方 CLI 直接 `LOAD vector; LOAD fts;` 报错“official extension has not been installed”；`CREATE_VECTOR_INDEX` 报函数未定义；`INSTALL` 会联网下载 `extension.ladybugdb.com`（本次网络很慢，卡在下载；无离线资源）。JAR 的 POM 也不含扩展库。
- **Android 自建时静态内置**：锁定 `v0.23.1` 的 extensions 子模块 `3e6d45b` 中，`extension_config.cmake` 在 `if(ANDROID_ABI)` 分支静态链接 `fts/json/vector/algo`；`generated_extension_loader` 会在打开数据库时 `autoLoadLinkedExtensions`（`database.cpp` 内存分支、`checkpointer.cpp` 打开后），记为 `STATIC LINK`，无需 `INSTALL`/联网。这是源码事实，**尚未实际编译 Android 产物验证**。
- **依赖注意**：JAR POM 声明 Apache Arrow 18.2.0（arrow-c-data/vector/memory-core）与 kotlin-stdlib 2.3.20。用本地 JAR 文件接入 Android 时必须自行补齐这些运行依赖，不能只看 JAR 单文件；文档“无额外依赖”不准确。

## 3. 768 维外部向量、预过滤、图查询、更新删除（Linux 实测 + 上游测试）

以下为 **Linux x86_64 CLI 0.23.0 + 官方 vector/fts 扩展**结果，属于内核语义验证，不等于 Android 性能或 Android 加载验证。

- **768 维外部向量**：`CREATE NODE TABLE Doc(id STRING PRIMARY KEY, src STRING, ts INT64, emb FLOAT[768])` 成功，写入后 `size(d.emb)=768`。扩展支持 `FLOAT[]`/`DOUBLE[]` 固定长度数组，带磁盘 HNSW，支持 cosine/l2/l2sq/dotproduct；向量由应用层传入，不需内置模型。
- **查询与排序**：写入 a/b/c 三个 768 维向量后 `CREATE_VECTOR_INDEX('Doc','vi','emb',metric:='l2')`，`QUERY_VECTOR_INDEX(..., k, efs:=50)` 返回 `b=0.070711 < a=0.141421 < c=1.414214`（显式 `ORDER BY distance`）。官方扩展 README 明确：返回行顺序不保证，不 `ORDER BY distance` 不能当排名用；`use_knn := true` 可走精确暴力回退，`auto` 对过滤查询自动用 NaviX adaptive-local。
- **来源/时间预过滤（向量）**：使用 projected graph：`CALL PROJECT_GRAPH('filtered', {'Doc': 'n.src = "x" AND n.ts >= 150'}, [])`，再 `QUERY_VECTOR_INDEX('filtered', ...)`；实测仅返回满足 `src='x'` 且 `ts>=150` 的 c（排除时间不符的 a 和来源不符的 b）。也可用 `PROJECT_GRAPH_CYPHER('g','MATCH ... RETURN n')` 做任意 Cypher 子集。projected graph 绑定到 connection，连接关闭即失效；需在同一连接创建并查询。注意实测不 `LOAD algo` 也能调用 `PROJECT_GRAPH`，但 Android 自建最好确认其静态依赖/符号完整。
- **图查询**：核心 Cypher 实测建 `Doc`/`Rel` 表、创建 a→b 关系、`MATCH (a)-[r]->(b)` 返回 `a,k,b`；向量/FTS 查询可与 `MATCH` 衔接回关系表（文档示例 `WITH node AS n MATCH (n)-[:PublishedBy]->(p)`）。
- **更新/删除**：
  - 核心实测 `MATCH (a:Doc {id:'a'}) SET a.text='updated'`、`DETACH DELETE b` 成功；**主键不可 SET**，报错要求先删后插（实测）。
  - 向量索引：`MATCH (a:Doc{...}),(c:Doc{...}) SET a.emb=c.emb` 后，旧的近邻距离 `0.141421` 不再出现，查询变为 `1.414214`（实测）；`DELETE b` 后查询不再返回 b（实测）。上游 `vector/test/test_files/update.test` 覆盖重复更新、checkpoint 重开、过滤后更新；`delete.test` 覆盖单条/批量删除。扩展 README 说明更新/删除是逻辑隐藏旧版本 + 新向量插入，长期写多会残留死 HNSW 边，需 `DROP_VECTOR_INDEX` + `CREATE_VECTOR_INDEX` 周期重建。
- **FTS（文档/上游测试 + Linux 实测）**：节点 `STRING` 属性可建 BM25 索引，`CREATE_FTS_INDEX` / `QUERY_FTS_INDEX` / `DROP_FTS_INDEX`；官方 `fts` Linux 扩展实测建索引后查询 `quantum machine` 返回 a、b（均 0.388380），用外层 `WITH node, score WHERE node.src='x' AND node.ts >= 150` 过滤后无命中（排除 a 的时间、b 的来源）；`SET` 改 a 文本后只剩 b（0.381391），`DELETE b` 后无命中。上游 `fts/test/test_files/update.test`、`deletion.test` 还覆盖事务内更新、MERGE 和连续删除。**没有预过滤参数**；要按来源/时间筛选只能在 `QUERY_FTS_INDEX` 后用外层 `WHERE`/`MATCH` 过滤，或按来源/时间分表/分索引；若先设 `TOP` 再外层过滤会先截断，可能不足 K。
- **许可范围提醒**：上述只验证功能语义；HNSW 近似召回率、过滤窄选择率下是否不足 K、10 万条耗时/内存/磁盘都**未测**，需按 README 的 10 万条 768 维同条件实验补做。

## 4. 许可证与维护

- **许可证**：主仓库及 extensions 为 MIT（`Copyright (c) 2022-2025 Kùzu Inc.; 2025-2026 Ladybug Memory Inc.`）；Maven POM 也声明 MIT。`ladybug-java` 仓库本身没有单独 LICENSE 文件（404），但 POM 指向主仓库 MIT。FTS 内置 Snowball 词干器为 BSD-3-Clause；另有 Arrow/Kotlin（Apache-2.0）、flatbuffers（Apache-2.0）等 Java 依赖和主库第三方组件，发布 APK/AAR 时需保留相应版权与许可文本，不能只放一句 MIT。
- **维护状态**：核心库更新活跃（最新 release `v0.23.1` 2026-11-29，仓库 2026-12-18 仍有提交；2026 年发布十余个版本）；`ladybug-java` 最近 push 2026-10-27，最新 commit 2026-08-10，Java 21 迁移在 2026-07-30。Android 支持只停留在 2025 年旧提交和每周手动 CI 示例，**未形成发布制品**。若采用自建 Android 构建，需要承担 NDK 构建、扩展静态链接、16 KiB 与加载器补丁的持续维护。

## 5. APK 增量可测值（本次实测；真实 Android 增量待补）

| 项目 | 实测值 | 说明 |
|---|---:|---|
| `lbug-0.23.0.jar` 总大小 | 32,043,648 B | 含 4 个桌面原生库 |
| Java `.class`（压缩后合计） | 26,671 B | 22 个类，几乎可忽略 |
| JAR 内 linux_amd64 原生库（压缩后） | 10,666,352 B | 31→10.2 MiB 级别 |
| JAR 内 linux_arm64 原生库（压缩后） | 9,656,640 B | 29.2 MB 原大小，非 Android 产物 |
| Maven 声明的 Arrow/FlatBuffers/Kotlin JAR | 约 4.37 MB 原大小 | 2,213,766+126,554+117,436+110,887+1,804,720 B；APK dex/压缩后另算 |
| 官方动态扩展原大小（参考） | vector 1,164,344 B；FTS 2,305,528 B；algo 1,309,944 B | Linux `.lbug_extension`，不能直接当 Android 静态链接增量 |

**目前没有官方 Android `.so`，所以无法给出可信的 APK 增量**。自建后应在同一 Hermes Go release 构建上分别比较加入前后，记录 `apkanalyzer apk file-size`（或 `unzip -l` 的压缩条目）、arm64/x86_64 各自 `jniLibs` 大小、冷/热启动与峰值内存；不要把上面的 Linux 库体积直接当 APK 增量。

## 6. 若坚持选用：Hermes Go 应用层须写什么

1. **构建与制品**：锁定 Ladybug + extensions 版本，用 NDK（需确认 16 KiB 页支持）分别为 `arm64-v8a`、`x86_64` 编译 JNI，确保静态链接 `fts/json/vector/algo` 全部成功、产出名与加载器一致、无 `libnetworkit.so` 等未打包依赖；用 `llvm-readelf -l` 验 LOAD 对齐，再生成 AAR/内置 `jniLibs`。
2. **Java/Kotlin 宿主层**：修正/替换 `Native.java` 的临时文件复制和命名逻辑，改用 `System.loadLibrary`/`nativeLibraryDir` 加载；Hermes Go 已用 AGP 9.1、minSdk 26、Kotlin 2.4，需把 Java 目标兼容性调来消费 Java 21 class（当前 `compileOptions` 是 Java 17，尚未验证）；补齐 Arrow/Kotlin 依赖或用不依赖 Arrow 的查询子集并裁剪。
3. **Flutter 桥接**：沿用现有插件思路新增 Android Kotlin 插件与 `MethodChannel`（现有 `hermes/*` channel 模式），提供 open/close、schema 初始化、参数化 Cypher 执行、向量 upsert/delete、图关系查询、FTS 查询；768 维向量通过 `PreparedStatement` 参数传 `FLOAT[]`，不要把 768 个数拼进 Cypher 文本。
4. **数据与索引模型**：建立来源/时间/模态/片段引用等节点与关系表；文本属性建 FTS 索引（按需分表避免无预过滤截断）；向量属性建 HNSW 索引，按来源/时间做 `PROJECT_GRAPH` 过滤并在同一连接查询；保留 M03/M09/M10 的原始引用与回源字段，不预置兴趣画像。
5. **一致性/运维**：固定单连接或明确线程模型；写入用事务，关闭前 checkpoint，处理 WAL 恢复；对更新/删除多的向量表定期重建索引；对近似检索保留精确基线对比并用 `use_knn` 兜底关键查询；处理 Android 生命周期/进程重启后的数据库路径与锁；补充 MIT + BSD-3 + Apache-2.0 第三方 notices。
6. **验收门槛**：先做 10 万条 768 维、来源/时间过滤、更新删除后重查、并发与 16 KiB 设备/模拟器实测，达不到再加回退方案；目前不建议仅凭文档宣称“支持 Android”就替换现有实现。

## 7. 复现命令与来源证据

```bash
# 制品与 Maven（实测）
curl -sS https://repo1.maven.org/maven2/com/ladybugdb/lbug/maven-metadata.xml
curl -sSL -o lbug-0.23.0.jar https://repo1.maven.org/maven2/com/ladybugdb/lbug/0.23.0/lbug-0.23.0.jar
unzip -l lbug-0.23.0.jar | grep -E 'lib|class'
unzip -p lbug-0.23.0.jar liblbug_java_native.so_linux_arm64 > linux_arm64.so
file linux_arm64.so; readelf -d linux_arm64.so | grep NEEDED; readelf -W -l linux_arm64.so | grep LOAD
javap -verbose -cp lbug-0.23.0.jar com.ladybugdb.Native | grep 'major version'
# 官方 release 资产（无 Android）
gh release view v0.23.1 -R LadybugDB/ladybug --json assets --jq '.assets[].name'

# Linux 最小语义实测（非 Android）
curl -sSL -o lbug_cli.tar.gz https://github.com/LadybugDB/ladybug/releases/download/v0.23.0/lbug_cli-linux-x86_64.tar.gz
tar xzf lbug_cli.tar.gz
# 在独立 HOME 下载官方扩展文件到 ~/.lbdb/extension/0.23.0/linux_amd64/{vector,fts}/：
#   https://extension.ladybugdb.com/v0.23.0/linux_amd64/vector/libvector.lbug_extension
#   https://extension.ladybugdb.com/v0.23.0/linux_amd64/fts/libfts.lbug_extension
# 核心图/更新/删除：实测见上文 Doc/Rel 脚本；向量 768 维：
#   LOAD vector; 建 FLOAT[768] 表、CREATE_VECTOR_INDEX、QUERY_VECTOR_INDEX ... ORDER BY distance
#   CALL PROJECT_GRAPH('filtered', {'Doc': 'n.src = "x" AND n.ts >= 150'}, [])
```

### 官方来源

- 主仓库与 release：https://github.com/LadybugDB/ladybug 、https://github.com/LadybugDB/ladybug/releases/tag/v0.23.1
- MIT 许可证：https://github.com/LadybugDB/ladybug/blob/main/LICENSE
- Java 绑定与 Android 示例：https://github.com/LadybugDB/ladybug-java ；示例 `examples/android-kotlin/app/build.gradle`（minSdk 26）、`.github/workflows/android-kotlin.yml`（只测配置/启动）、[PR #8](https://github.com/LadybugDB/ladybug-java/pull/8)（明说无 Android 原生制品）
- 系统要求文档（Android ARMv8-A/API21 声明）：https://github.com/LadybugDB/ladybug-docs/blob/main/src/content/docs/system-requirements.md
- 扩展静态链接配置（Android 分支）：https://github.com/LadybugDB/extensions/blob/3e6d45bba993dbcb0a2b80921b9fa5f544b44bb6/extension_config.cmake
- 扩展自动加载/构建：https://github.com/LadybugDB/ladybug/blob/v0.23.1/src/extension/CMakeLists.txt 、`generated_extension_loader.cpp.in`、`extension_manager.cpp`
- 向量扩展文档与 README：https://github.com/LadybugDB/ladybug-docs/blob/main/src/content/docs/extensions/vector.mdx 、https://github.com/LadybugDB/extensions/blob/3e6d45bba993dbcb0a2b80921b9fa5f544b44bb6/vector/README.md
- FTS 文档与更新/删除测试：https://github.com/LadybugDB/ladybug-docs/blob/main/src/content/docs/extensions/full-text-search.mdx 、https://github.com/LadybugDB/extensions/tree/3e6d45bba993dbcb0a2b80921b9fa5f544b44bb6/fts/test/test_files
- 历史 Android 构建提交：https://github.com/LadybugDB/ladybug/commit/acf3d4c6 、https://github.com/LadybugDB/ladybug/commit/51151cf4
- Java 21 迁移：https://github.com/LadybugDB/ladybug-java/commit/0111e0ad
- Android 示例与 CMake：https://github.com/LadybugDB/ladybug-java/blob/main/examples/android-kotlin/app/src/main/kotlin/com/ladybugdb/example/MainActivity.kt 、https://github.com/LadybugDB/ladybug/blob/v0.23.1/CMakeLists.txt#L317-L321
