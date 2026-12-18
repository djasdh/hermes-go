# P0：复用现成的 Android 离线检索能力

2026-12-19，已选 **sqlite-vec 0.1.9 + AndroidX sqlite-bundled 2.7.1** 接入 M03。目标是减少应用要维护的代码，让 Agent 自主组合搜索、回源、关联和实际操作。没有要求每个来源都复制进同一数据库。

| 发布物核查 | 取舍 |
|---|---|
| [sqlite-vec](sqlite-vec.md) | 用 NDK 重编译扩展，复用原表和 `vec_distance_cosine`，避免 `vec0` 的可空字段、排除项和同分截断问题 |
| [AppSearch](appsearch.md) | 宽查询评分窗口会漏掉旧记录 |
| [ObjectBox](objectbox.md) | 5.4.2 的过滤检索有不足 K 的实测反例，原生引擎另有许可 |
| [LadybugDB](ladybug.md) | 核查的 Java 发行包缺少 Android 原生库，需要自行维护构建链 |

## 集成后的 Hermes Go APK

使用 NDK、CMake 3.22.1 和 Gradle 构建 `:app:assembleX64Debug :app:assembleX64DebugAndroidTest :app:assembleArm64Debug`，安装 x64 主包和测试包，在 Android 36 x86_64 飞行模式模拟器执行：

```sh
adb shell am instrument -w -e class io.github.djasdh.hermes_go.offline.vectors.VectorStoreDeviceTest io.github.djasdh.hermes_go.test/android.test.InstrumentationTestRunner
adb logcat -d -s VectorStoreTest
```

四项通过。1,024 条对照 Kotlin 基线的 Top-10 顺序、分数，另测旧表、过滤、更新删除和回滚。10 万条 768 维随机数据每批 1,000 条，含生成及写入约 6.68 秒，文件 416,190,464 字节。四次全范围 Top-10 为 303–309 ms，来源和时间筛到 50 条候选时为 0–1 ms（毫秒计时精度）。每次首位都是旧记录 102。仅代表该模拟器 Debug 构建，未加载模型。

两个 APK 内 `libhermes_vec.so`、`libsqliteJni.so` 的 ELF LOAD 段对齐均为 `0x4000`，两库压缩大小合计分别为 ARM64 668,982 字节、x64 682,626 字节。未在 ARM64 真机或 16 KiB 页设备运行。以下是选型时的独立探针，`vec0` 的性能数据不代表最终 APK 的标量距离查询。

## 先看实际任务

1. **给下午会议的组织者拨号**：M07 取会议组织者邮箱 → M08 `findByEmail` → 回查当前号码 → 现有 `phone_intent` 的 `dial` 打开系统拨号界面。邮箱缺失、共享邮箱、同名或多号码时返回候选。这里不需要图数据库，也不需要长期复制通讯录和参会名单。
2. **根据 B 站近期推送猜动画喜好**：M09 按应用和时间分页返回实际可见的通知，必要时再搜媒体。Agent 区分普通曝光和追番提醒，说明推断依据与不确定性。没有数据可以回答未知。应用不预设动画分类、兴趣评分、用户画像或推荐流程。
3. **在所有图片和视频里找相似内容**：M01 提供外部向量，数据库要支持向量空间隔离、来源和时间筛选、Top-K、更新与删除，返回引用、模态和片段位置，M10 校验再回源。这里才需要专门评估向量检索。

## 独立 Android 对照实验

| 路线 | 10 万条 768 维向量 | 主要限制 |
|---|---|---|
| [AppSearch LocalStorage 1.1.0 实验](appsearch-probe.md) | 全范围漏掉完全相同的查询样本；缩小范围能命中 | 约 3 万候选的评分边界；不能把小数据成功外推为全库正确 |
| [sqlite-vec 0.1.9 实验](sqlite-vec-probe.md) | 首位自匹配及过滤检查通过；全范围 82–124 ms，限定来源和时间 34–35 ms | 仅独立原生进程，需验证 APK 接入、16 KiB 和 ARM64 |

合成数据不涉及真实用户或模型。两条路径返回负载不同，不按延迟直接排榜。ObjectBox、LadybugDB 未参加这组 Android 十万条同条件测试。ObjectBox Java SDK 与工具链许可证不同：[生成器](https://github.com/objectbox/objectbox-java-generator#license) 为 AGPLv3，官方称其不影响应用分发。隔离构建运行过一次生成器，未将生成代码或依赖引入项目。

## 选择门槛

兼容项目 minSdk 26、arm64-v8a 和 x86_64，离线可用，不依赖设备外的常驻服务。除功能正确性外还需比较真实 APK 体积增量、峰值内存、首次和重复查询、更新删除后重查、并发读写及维护代价。近似检索应与精确基线对比 Recall@10，尤其覆盖旧条目、窄过滤和稀疏命中；单个自匹配通过不是召回率结论。候选不能满足时保留现有实现，避免再造一个索引、分片或图遍历引擎。
