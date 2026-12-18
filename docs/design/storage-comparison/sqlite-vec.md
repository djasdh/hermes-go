# sqlite-vec Android 核查：接入路径、16 KB、能力与 M03 落点

> 本文保留接入前的独立核查记录。最终采用原表和 sqlite-vec 标量函数，APK 验收见[集成结果](README.md#集成后的-hermes-go-apk)。

2026-12-19。对象：[asg017/sqlite-vec](https://github.com/asg017/sqlite-vec) 最新稳定 [v0.1.9](https://github.com/asg017/sqlite-vec/releases/tag/v0.1.9)（2026-03-31）与预发布 [v0.1.10-alpha.4](https://github.com/asg017/sqlite-vec/releases/tag/v0.1.10-alpha.4)（2026-05-18）。仅在 `/home/umr/.cache/hgo-compare/sqlite-vec` 做独立实测；未改项目依赖、未用 adb/模拟器。设备端原生进程的 10 万条性能实验见同目录 [sqlite-vec-probe.md](sqlite-vec-probe.md)，本文补充 APK 接入、16 KB、功能边界和应用层改造点。

## 结论（关键决策点）

1. **现成 Kotlin 接入路径存在**：[androidx.sqlite:sqlite-bundled](https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-bundled/2.7.1/sqlite-bundled-2.7.1.pom) 自 **2.6.0** 提供 `BundledSQLiteDriver.addExtension(file, entryPoint)`，2.7.1（2026-09-09）打包 SQLite 3.50.1，AAR 的 `libsqliteJni.so` 为标准 16 KB ELF 对齐（`LOAD ... 0x4000`）。这是目前唯一维护中的官方 Kotlin/Android 路径；官方 sqlite-vec 不发布 AAR（[#102](https://github.com/asg017/sqlite-vec/issues/102) 仍开放），Maven Central 查无 `sqlite-vec` 制品，也未发现维护中的第三方 Kotlin AAR。
2. **官方 Android 预编译 `vec0.so` 不能直接用于 16 KB 合规包**：v0.1.9 的 aarch64/x86_64 包均为 NDK r27 编译、`LOAD` 对齐 `0x1000`（4 KB）；上游 16 KB PR [#254](https://github.com/asg017/sqlite-vec/pull/254)、[#249](https://github.com/asg017/sqlite-vec/pull/249) 仍开放，op-sqlite 已因此被 Play 拒绝（[#366](https://github.com/OP-Engineering/op-sqlite/issues/366)）。必须从 amalgamation 自行重编；Hermes Go 使用的 NDK 28.2.13676358 默认产出 `0x4000`，实测通过。
3. **不是免费替代**：接入后每 ABI APK 约增加 **0.73–0.75 MB 压缩 / 1.37–1.47 MB 原始**（按文件大小估算，非整包 APK 实测），并引入第二套 SQLite 引擎（3.50.1）。稳定版只有**分块暴力扫描**，没有 ANN；alpha.4 的 DiskANN/IVF/rescore 明确拒绝 metadata/partition 列，无法直接做来源/时间预过滤。若 M03 只需精确 Top-K + 过滤，现有纯 Kotlin 基线可保留；看重 C 实现检索速度、SQL 预过滤、同库 FTS5/关系联接时再采用 v0.1.9。
4. **稳定版语义缺口需应用层兜底**：v0.1.9 不支持 `INSERT OR REPLACE`（报主键冲突）；`NOT IN` 返回不完整；metadata 列拒绝 `NULL`；同分不保证按 id 升序。应用层必须事务内 UPDATE/INSERT、过量取回后过滤、可空字段用辅助列或哨兵、自行稳定排序。
5. **驱动不能混用同一数据库文件**：现有 `NotificationHistoryStore`、`VectorStore` 使用系统 framework SQLite；sqlite-vec 只能经 bundled SQLite 加载。建议向量先用独立私有库；若共用，需把相关 store 全部迁到 `BundledSQLiteDriver`，并避免两个引擎同时打开同一文件。

## 证据来源

| 来源 | 核实到的事实 |
|---|---|
| [GitHub API repo](https://api.github.com/repos/asg017/sqlite-vec)（2026-12-19 查询） | 8309 stars、非归档、265 open issues；`pushed_at` 2026-05-18；API `license=Apache-2.0` |
| [LICENSE-MIT](https://github.com/asg017/sqlite-vec/blob/main/LICENSE-MIT)、[LICENSE-APACHE](https://github.com/asg017/sqlite-vec/blob/main/LICENSE-APACHE)、[sqlite-dist.toml](https://github.com/asg017/sqlite-vec/blob/main/sqlite-dist.toml) | `license = "MIT OR Apache-2.0"`，双许可，与项目 AGPL-3.0 兼容；采用时须补 `THIRD_PARTY_NOTICES.md` |
| [v0.1.9 release](https://github.com/asg017/sqlite-vec/releases/tag/v0.1.9)、[v0.1.8...v0.1.9 compare](https://github.com/asg017/sqlite-vec/compare/v0.1.8...v0.1.9) | v0.1.9 只比 v0.1.8 多 3 个提交，修复长文本（>12 字符）metadata 列 `DELETE` 的 `SQLITE_DONE` 泄漏（#274/#275）；稳定版含 aarch64/armv7a/i686/x86_64 `.so`，无 AAR |
| [v0.1.10-alpha.4](https://github.com/asg017/sqlite-vec/releases/tag/v0.1.10-alpha.4)、[源码 main](https://github.com/asg017/sqlite-vec/blob/main/sqlite-vec.c) | 预发布，含 DiskANN/IVF/rescore；源码构造校验拒绝 metadata/partition 列与这些索引共存（`rescore` 亦拒绝两者） |
| [Android 和 iOS 文档](https://github.com/asg017/sqlite-vec/blob/main/site/using/android-ios.md)、[vec0 文档](https://github.com/asg017/sqlite-vec/blob/main/site/features/vec0.md)、[KNN 文档](https://github.com/asg017/sqlite-vec/blob/main/site/features/knn.md) | 官方仅称“把 `.so` 放进 Android 工程”，AAR 待办；metadata 上限 16、partition key 上限 4（仅 `=`）、auxiliary 上限 16（不可用于 KNN WHERE）；`k = ?` 查询 |
| [版本策略](https://github.com/asg017/sqlite-vec/blob/main/site/versioning.md) | pre-v1，0.x/minor 可破坏兼容；Android `.so` 动态加载器 `sqlite3_vec_init` |
| [AndroidX SQLite 发布说明](https://developer.android.com/jetpack/androidx/releases/sqlite#2.6.0) | 2.6.0（2025-09-10）新增 `BundledSQLiteDriver.addExtension`；minSdk 升至 23；2.7.1（2026-09-09） |
| [Bundled 2.7.1 POM](https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-bundled/2.7.1/sqlite-bundled-2.7.1.pom)、[AAR](https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-bundled-android/2.7.1/sqlite-bundled-android-2.7.1.aar)、[sources](https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-bundled/2.7.1/sqlite-bundled-2.7.1-sources.jar) | `addExtension(fileName)` / `addExtension(fileName, entryPoint)`；AAR 含 4 个 ABI；`minSdk 23`、`minCompileSdk 34`、`minAGP 8.1.1`；native 导出 `sqlite3_load_extension` / `sqlite3_enable_load_extension` |
| [16 KB 页面大小官方页](https://developer.android.com/guide/practices/page-sizes) | 面向 Android 15（API 35）+ 的应用在 Play 64 位设备必须支持 16 KB；页面写明 **2027-02-01** 起不支持的更新无法发布；NDK r28+ 默认 16 KB 对齐，r27 及以下需 `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` |
| [op-sqlite #366](https://github.com/OP-Engineering/op-sqlite/issues/366) | 使用 4 KB 对齐的预编译 `libsqlite_vec.so` 被 Play 拒绝（2025-11 起要求） |

## Android 接入路径与项目约束

- 项目约束：`app/android/app/build.gradle.kts` `minSdk=26`、flavor `arm64-v8a`/`x86_64`、`jniLibs.useLegacyPackaging=true`（第 124 行）；Flutter 默认 `compileSdk/targetSdk=36`、`ndkVersion=28.2.13676358`。AndroidX bundled 的 minSdk 23 / minCompileSdk 34 均满足；当前工程**没有** `androidx.sqlite` 依赖（本次未添加）。
- AAR 原生库实测（2.7.1）：`jni/{arm64-v8a,armeabi-v7a,x86,x86_64}/libsqliteJni.so`；全部 `LOAD` 对齐 `0x4000`；ELF 注明 NDK r20、Android 21；manifest minSdk 23。`arm64-v8a` 版本字符串为 `3.50.1`，含编译项 `ENABLE_FTS3/FTS4/FTS5`、`ENABLE_STAT4`、`ENABLE_RTREE`、`ENABLE_MATH_FUNCTIONS`、`THREADSAFE=2`，含 `trigram` 分词器。
- 加载方式（示意，未编译进工程）：

```kotlin
val driver = BundledSQLiteDriver().apply {
    addExtension(
        File(context.applicationInfo.nativeLibraryDir, "libvec0.so").absolutePath,
        "sqlite3_vec_init", // 官方/重编 vec0.so 均导出此符号
    )
}
val db = driver.open(dbFile.absolutePath)
try {
    db.prepare("SELECT vec_version()").use { st ->
        if (st.step()) st.getText(0)
    }
} finally {
    db.close()
}
```

- 把重编产物以 `libvec0.so` 放进 `app/src/main/jniLibs/{arm64-v8a,x86_64}/`。项目已开启 `useLegacyPackaging=true`，安装时 `.so` 解压到只读 `nativeLibraryDir`，上述路径可用；不要从应用可写目录 `dlopen`。2.6.0 起 `addExtension` 对之后打开的每个连接生效；驱动与连接非线程安全（多线程模式），按现有 `VectorStore` 方式每次操作打开/关闭或串行化。
- 需自编 `.so`：从 v0.1.9 amalgamation 使用项目 NDK 28.2（默认 `0x4000`）编译；arm64 可加 `-DSQLITE_VEC_ENABLE_NEON`（仅 arm64 可定义，x86_64 定义会因 NEON  intrinsics 编译失败）。官方 4 KB 产物不要直接入包。
- 测试影响：现有 `VectorEngineTest` 是纯 JVM 测试；`BundledSQLiteDriver` 只在 Android 上能加载 `libsqliteJni.so`，本地 JVM 单测无法实测 bundled 路径，需真机/instrumented 测试或宿主 SQLite 脚本覆盖语义；验证必须先于打开数据库，保留现有 `storeRejectsInvalidArgumentsBeforeTouchingDatabase` 行为。

## 功能核对（M03 契约映射）

下述“实测”除特别注明外，为本机 Linux x86_64 `sqlite3 3.55.0` 加载 v0.1.9 Linux `.so`；Android x86_64 模拟器数据见 [sqlite-vec-probe.md](sqlite-vec-probe.md)。

| 能力 | 实测 / 证据 | 应用层要求 |
|---|---|---|
| 768 维外部向量 | 实测 `embedding float[768] distance_metric=cosine`，可在单事务写入 1000 条 `vec_f32`/3072 字节紧凑 BLOB，查询向量用 BLOB `MATCH` 命中；`distance` 为余弦距离（同向 0、正交 1），`score = 1 - distance`；JSON 亦可 | 复用 `VectorCodec` 输出 Float32 BLOB；校验零向量/非有限值/维度；结果降序按 `distance` 升序并换算分数 |
| 存储与耗时 | 实测 1000×768 + metadata/aux：3,358,720 B，3358.7 B/条，较裸向量 3,072,000 B 多 9.33%（含未填满 chunk 开销）；1000 条无 aux 约 3248 B/条。本机查询 2.6 ms（全量）/1.4–1.6 ms（过滤），仅宿主参考。同目录探针：Android x86_64 模拟器 10 万条全量 81.8–124.1 ms、来源+时间过滤 33.6–35.0 ms，库 305,356 KiB（约 3127 B/条） | 真机 ARM64 需实测；`getStats.storageBytes` 取 DB 文件大小（含 shadow tables；是否含 WAL 由应用定义） |
| 算法/ANN | 稳定 v0.1.9 源码无 DiskANN/IVF/rescore（grep 0），仅 vec0 分块暴力扫描（默认 `chunk_size=1024`）；alpha.4 含三者但源码明确拒绝 metadata/partition 列共存；官方 Android 预编译未定义 `SQLITE_VEC_ENABLE_NEON`（编译器可能自动向量化，未验证） | 稳定版是精确检索，非近似；语料规模大时用自编 NEON/ARM 实测；不要依赖 alpha ANN 做 M03 预过滤 |
| 时间/来源预过滤 | 实测 metadata 列约束在 KNN 前生效：查询向量与偶数行最近时，`k=5 AND label='odd'` 仍返回 5 条奇数行；`source_type='photo' AND source_time>=1010 AND source_time<1014` 只返回范围内 3 条；metadata 支持 `= != > >= < <=`，`IN (...)` 实测可用；`NOT IN` 实测只返回 1/2 条，不可用；主键 `id !=` 也出现漏条；metadata 列拒绝 NULL（`Expected integer ... received NULL`） | 过滤列（`space_id/source_type/source_id/modality/source_time` 等，≤16 列）全部声明为 metadata；时间用 `>= from AND < to` 实现左闭右开；可空 `sourceTime` 用辅助列或哨兵 + `has_time` 标志；空列表直接返回空；不使用 `NOT IN`；空间前缀/分片可用 partition key（仅 `=`，每分区需数百条） |
| exclusions / 最低分 / 同分 | `rowid IN (...)`、metadata `IN` 可用；`NOT IN` 不完整；没有内建按 id 排序；同分结果次序与插入/rowid 相关 | `excludeIds` 用过量取回（`topK + excludeIds.size`）后过滤，或候选集 `IN`；`minScore` 在排序结果后过滤；需满足“同分 id 升序”时应用层稳定排序，并注意边界同分需多取 |
| 全文与关系 | `vec0`、普通关系表、FTS5 虚拟表可在同一 DB 同一事务；实测 TEXT 主键 `id` 可直接 join，事务 rollback 生效。AndroidX bundled SQLite 含 FTS5/trigram；宿主实测 unicode61 对连续中文“海边日落”可按整词/前缀匹配，trigram 查询 2 字“海边”无结果、3 字“海边日”命中 | sqlite-vec 不提供全文/关系；应用层另建 FTS5 表并决定中文分词（trigram 至少 3 字或外部词典/分词器），按 `id` 与 vec0 join；删除/更新须同事务维护两侧；关键词与向量可并行召回后融合 |
| 增删改/批量 | 实测 `UPDATE` 向量或 metadata、`DELETE WHERE id/元数据`、清空均可用；v0.1.9 修复长 metadata `DELETE`；事务内批量写入可回滚。`INSERT OR REPLACE` 在 v0.1.9 报 `UNIQUE constraint failed on v primary key`（alpha.4 可用） | 稳定版 upsert：事务内按 `id`/rowid `UPDATE`，受影响为 0 再 `INSERT`（或先 DELETE 后 INSERT）；不要用 `CONFLICT_REPLACE`；批量写前完成全部校验并包事务 |
| 主键/空间/统计 | TEXT 主键可用（插入/KNN/更新/删除/join 实测），但 TEXT 主键表查询 `rowid` 报 `no such column`；vec0 固定列维度，`float[768]` 无法写其他维度 | `id` 直接作 TEXT PK；按 `spaceId` 每空间建表（维度可变）或固定 768 表加 `space_id` metadata，并在应用层维护维度冲突校验；`getStats` 由应用 SQL 统计 count/不同 `(source_type,source_id)`/文件字节；不同空间查询互斥先短路 |

## 16 KB、许可与 APK 增量实测

- 16 KB：官方 v0.1.9 `vec0.so`（arm64/x64）及 alpha.4 均为 `LOAD ... 0x1000`；AndroidX bundled 2.7.1 为 `0x4000`；自编 v0.1.9（NDK 28.2.13676358，API 26，含/不含 `-DSQLITE_VEC_ENABLE_NEON`）全部 `0x4000`。项目 targetSdk 36，按官方页属于必须支持范围（更新发布硬期限 2027-02-01）。
- 许可：sqlite-vec `MIT OR Apache-2.0`，与项目 AGPL-3.0 兼容；AndroidX bundled Apache-2.0；SQLite 公共领域。若引入须更新 `THIRD_PARTY_NOTICES.md` 及分发许可文本。
- 维护：v0.1.9 稳定（2026-03-31）后只有 alpha 至 2026-05-18；main 最后提交 2026-05-18，至 2026-12-19 约 7 个月无提交，265 open issues，16 KB 修复未合入；pre-v1 破坏性变更风险需固定版本/自编源码。

| 产物（实测字节） | 原始 | deflate/gzip |
|---|---:|---:|
| 官方 v0.1.9 arm64 `vec0.so` | 151,680 | gzip9 59,522（strip 后 141,080 / 56,134） |
| 官方 v0.1.9 x86_64 `vec0.so` | 140,688 | gzip9 56,355（strip 后 130,608 / 53,097） |
| 自编 v0.1.9 arm64 标量 / NEON（`0x4000`） | 131,904 / 134,896 | 52,218 / 54,272 |
| 自编 v0.1.9 x86_64 标量（`0x4000`） | 127,272 | 53,073 |
| AndroidX bundled 2.7.1 arm64 `libsqliteJni.so` | 1,281,456 | AAR deflate 645,789 / gzip9 642,046 |
| AndroidX bundled 2.7.1 x86_64 `libsqliteJni.so` | 1,189,688 | AAR deflate 626,525 / gzip9 622,771 |
| AndroidX 2.7.1 `sqlite-bundled-android` + `sqlite-android` classes.jar | 17,091 + 39,142 | gzip9 14,483 + 34,955 |

- **估算增量**：arm64 原始约 **1.47 MB**、按 AAR deflate/gzip 相加约 **0.75 MB**；x86_64 原始约 **1.37 MB**、约 **0.73 MB**。未计入 zip 条目/对齐/DEX 合并与 R8，且**未实际构建整包 APK**，只能作为可测基线；现有 release APK 为 arm64 137,596,255 B、x64 20,076,215 B，`zipinfo` 证实当前 `.so` 为 deflate 压缩（配合 `useLegacyPackaging=true`），因此压缩增量口径可用。
- 后续整包实测命令：引入依赖与 `libvec0.so` 前后分别构建 release，比较 APK 文件大小；对产物跑 `zipalign -c -p -P 16 -v 4 app.apk`（build-tools 36 实测支持 `-P 16`，用于检查未压缩 `.so` 页对齐；当前压缩模式则另查解压后 `libvec0.so` 的 `readelf` 对齐）。

## 复现命令（本次独立缓存实测）

```bash
CACHE=/home/umr/.cache/hgo-compare/sqlite-vec
mkdir -p "$CACHE/release-0.1.9" && cd "$CACHE/release-0.1.9"
for a in sqlite-vec-0.1.9-loadable-android-aarch64.tar.gz \
         sqlite-vec-0.1.9-loadable-android-x86_64.tar.gz \
         sqlite-vec-0.1.9-loadable-linux-x86_64.tar.gz \
         sqlite-vec-0.1.9-amalgamation.tar.gz checksums.txt; do
  curl -fsSLO "https://github.com/asg017/sqlite-vec/releases/download/v0.1.9/$a"
done
tr -d '\r' < checksums.txt | sha256sum -c 2>/dev/null | grep -E 'android-(aarch64|x86_64)|linux-x86_64|amalgamation' || true
# 期望：android-aarch64 76f60d4d...、android-x86_64 11e0b3db...、linux-x86_64 b959baa1...、amalgamation 3acd67cb...
mkdir -p arm64 x64 linux amalg
tar -xzf sqlite-vec-0.1.9-loadable-android-aarch64.tar.gz -C arm64
tar -xzf sqlite-vec-0.1.9-loadable-android-x86_64.tar.gz -C x64
tar -xzf sqlite-vec-0.1.9-loadable-linux-x86_64.tar.gz -C linux
tar -xzf sqlite-vec-0.1.9-amalgamation.tar.gz -C amalg
readelf -lW arm64/vec0.so | grep LOAD   # 0x1000，非 16 KB

# 宿主语义测试（Linux sqlite3 3.55.0；文件见缓存 release-0.1.9/、release/）
sqlite3 :memory: ".load $CACHE/release-0.1.9/linux/vec0.so" \
  "select vec_version(); create virtual table t(e float[768] distance_metric=cosine); insert into t(e) values (vec_f32(zeroblob(3072)));"

# 自编 16 KB 产物（NDK 28.2.13676358 + 官方 3.45.3 amalgamation 头文件）
# sqlite3.h/sqlite3ext.h 来自 https://www.sqlite.org/2024/sqlite-amalgamation-3450300.zip
NDK=/opt/android-sdk/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin
cd "$CACHE/build"
$NDK/aarch64-linux-android26-clang -O3 -fPIC -shared \
  -I../vendor345 -I../release-0.1.9/amalg -DSQLITE_VEC_ENABLE_NEON \
  ../release-0.1.9/amalg/sqlite-vec.c -o libvec0-arm64.so -lm
$NDK/llvm-strip --strip-unneeded libvec0-arm64.so
$NDK/llvm-readelf -lW libvec0-arm64.so | grep LOAD   # 0x4000

# AndroidX bundled 2.7.1 AAR / 源码检查
cd "$CACHE/androidx"
curl -fsSLO https://dl.google.com/dl/android/maven2/androidx/sqlite/sqlite-bundled-android/2.7.1/sqlite-bundled-android-2.7.1.aar
unzip -l sqlite-bundled-android-2.7.1.aar | grep -E 'libsqliteJni|classes.jar'
unzip -q -o sqlite-bundled-android-2.7.1.aar -d bundled-android
readelf -lW bundled-android/jni/arm64-v8a/libsqliteJni.so | grep LOAD   # 0x4000

# 结论来源（API 快照）
gh api repos/asg017/sqlite-vec --jq '{license:.license.spdx_id,pushed_at,archived,open_issues_count}'
gh api repos/asg017/sqlite-vec/releases/latest --jq '{tag_name,published_at,prerelease}'
gh api repos/asg017/sqlite-vec/pulls/254 --jq '{state,title,merged_at}'
```

## 实测 / 推断边界

- **已实测**：官方产物哈希/ELF 对齐与尺寸、NDK 28.2 重编尺寸与对齐、AndroidX 2.7.1 AAR 结构/符号/编译选项/原生库对齐、发布与维护元数据、宿主 SQLite 上 v0.1.8/v0.1.9 的 768 维插入/KNN、metadata 预过滤、`IN`/`NOT IN` 行为、NULL 限制、更新/删除/事务/主键/join/FTS5/存储字节。
- **未实测（需真机/整包）**：AndroidX `BundledSQLiteDriver.addExtension` 与重编 `libvec0.so` 在 Android 真实进程中的加载和查询、ARM64 性能与内存、实际构建 APK 的最终体积/DEX 增量、64 位中文 FTS5 分词质量与 16 KB 设备启动验证。
- **推断/建议**：按文件压缩大小估算的 APK 增量；单空间/每空间建表方案；在 metadata 前过滤收益与中文分词选型。均需按上文复现命令或真机验收确认。
