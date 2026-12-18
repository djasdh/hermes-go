# AppSearch LocalStorage 1.1.0：Android 离线复现实验

2026-12-19。在独立测试 APK 上验证，不向 Hermes Go 添加依赖。**宽范围查询未通过自匹配检查**：库中确实存在相同的向量，但相似度第一名可能不是它。仅看延迟会高估该方案。

## 环境与复现

- Android 36 Google APIs x86_64，KVM，全新模拟器，飞行模式，APK 不声明网络权限。AGP 9.1.0、JDK 17、minSdk 26、compile/target 36，直接依赖 `androidx.appsearch:appsearch` 和 `androidx.appsearch:appsearch-local-storage`，均为 1.1.0。用 `LocalStorage`，非系统或 Play 服务后端。
- 单一 `Item` 文档类型。`v` 为 `EmbeddingPropertyConfig`，索引 `INDEXING_TYPE_SIMILARITY`；`t` 为 `LongPropertyConfig`，索引 `INDEXING_TYPE_RANGE`。清空应用数据后顺序写入 100,000 条，每批 100 条，每次检查批量写入结果。ID 是十进制 `0..99999`，`t` 等于 ID，偶数命名空间 `photo`，奇数 `video`。`t` 模拟时间顺序，并非真实时间。
- 只初始化一次 Java `Random(42)`。每条按序取 768 个 `nextFloat() - 0.5f`，构造 `EmbeddingVector(values, "v1")`，不量化。复制 ID 102 的向量作为查询。无需下载权重；测的是数据库检索，不测语义模型。
- `SearchSpec` 启用数值搜索、列表过滤语言，用 `addEmbeddingParameters` 传入上面的查询向量，第一页 10 条。排序为 `max(this.matchedSemanticScores(getEmbeddingParameter(0), "COSINE"))`，保持默认降序。查询表达式 `semanticSearch(getEmbeddingParameter(0), -1, 1.01, "COSINE")`，空格后追加表中的条件。严格阈值对照组仅把 `-1` 改为 `0.2`。

## 结果

边写入边测，每组四次，从调用搜索到获取第一页并检查 ID。1,000 条时全范围约 6.7–13.3 ms，10,000 条时约 19.2–22.2 ms。增加 `photo` 以及 `t >= 100 t < 200` 过滤后，分别约 3.3–8.2 ms、17.9–18.4 ms。均检查了第一名为 102、共 10 项和所有返回项符合过滤条件，未逐项比对其余九名的精确次序。

100,000 条写入完成约 20.7 秒（含生成随机数和以上小规模查询），`run-as dev.hgo.probe du -sk files` 为 599,576 KiB，含应用文件开销。全范围首次查询即未通过第一名检查。保留数据，重启测试进程复查：

| 附加条件 | 第一名 ID | 余弦得分 | 自匹配 |
|---|---:|---:|---|
| `t >= 100 t < 200` | 102 | 1.000 | 通过 |
| `t < 30102` | 102 | 1.000 | 通过 |
| `t < 30103` | 8880 | 0.139 | 失败 |
| `t < 50000` | 40440 | 0.144 | 失败 |
| 无 | 85499 | 0.149 | 失败 |
| 无，最低分 0.2 | 102 | 1.000 | 通过 |

该临界点与 [AOSP Icing 的 `num_to_score` 默认值 30,000](https://android.googlesource.com/platform/external/icing/+/refs/heads/main/proto/icing/proto/search.proto) 一致：从最新记录算，102 恰好从第 30,000 变成第 30,001。此处是对现象的解释，不宣称所有 Android 后端或版本都受相同上限约束。提高阈值会改变候选集，不能保证所有查询既不漏召回又能补满 K。

## 文档关系对照

在单独的 `links` 库创建 `Event` 和 `Attendee`。由应用使用 `DocumentIdUtil.createQualifiedId` 生成事件引用，写入 `Attendee.eventRef`（`JOINABLE_VALUE_TYPE_QUALIFIED_ID`）。`Event` 查询使用 `JoinSpec("eventRef")` 关联 `Attendee`。验证首次关联、改写为其他引用、恢复后删除参与者，三次返回关联数量为 1、0、0。此处是合成文档，不是读取真实日历、自动推断邮箱相等或系统联系人拨号。

**选型影响**：小范围检索可继续考虑。若必须靠应用分片、合并、反复调阈值来保证全库检索，维护成本就偏离了复用现有索引的目标。模拟器结果不能用来预测 ARM64 性能，也不能代替中文内容质量评测。
