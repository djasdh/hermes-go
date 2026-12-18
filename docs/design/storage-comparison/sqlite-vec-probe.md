# sqlite-vec 0.1.9：Android 离线复现实验

2026-12-19。与 [AppSearch 对照实验](appsearch-probe.md) 使用同一个 Android 36 x86_64 模拟器、同一数据生成序列和过滤条件。飞行模式，`getconf PAGE_SIZE` 为 4096。**原生进程成功加载并检索，不代表系统 SQLite 或最终 APK 已经支持该扩展。**

## 实验路径

- 用 `gh release download v0.1.9 -R asg017/sqlite-vec -p 'sqlite-vec-0.1.9-loadable-android-x86_64.tar.gz'` 获取[官方扩展](https://github.com/asg017/sqlite-vec/releases/tag/v0.1.9)。SQLite 使用[上游 3.50.4 合并源码](https://www.sqlite.org/2025/sqlite-amalgamation-3500400.zip)（公共领域）。
- 使用 NDK 28.2.13676358 `x86_64-linux-android26-clang -O2` 将测试入口和 `sqlite3.c` 编成独立命令行程序，链接 `-ldl -lm`。将程序和 `vec0.so` 送入模拟器的独立测试目录，从同一目录运行。仅在该程序自己的 SQLite 连接启用并加载该扩展。
- 表：`CREATE VIRTUAL TABLE items USING vec0(v float[768] distance_metric=cosine, source integer, t integer)`。`rowid` 和 `t` 是 `0..99999`，`source` 是编号模 2。每 100 条一事务，预编译插入语句，将 Float32 数组作为 3072 字节 BLOB 绑定。
- 顺序复现 Java `Random(42)`：初值 `42 XOR 0x5DEECE66D`，每个元素先乘 `0x5DEECE66D` 加 11 取低 48 位，取高 24 位除以 `2^24` 再减 0.5。保存 102 号向量作查询。
- 全范围：`SELECT rowid FROM items WHERE v MATCH ? AND k=10 ORDER BY distance`。过滤组在排序前追加 `AND source=0 AND t>=100 AND t<200`。每组 4 次，计时含准备查询、执行与取回 ID；每次检查首条为 102、共 10 条、过滤组每项符合条件。未逐项比对其余九名排序。

| 条数 | 累计生成、写入及先前查询 | 全范围 Top-10 | 限定来源和时间 Top-10 |
|---:|---:|---:|---:|
| 1,000 | 88 ms | 1.32–1.82 ms | 0.87–0.90 ms |
| 10,000 | 881 ms | 8.55–9.25 ms | 3.46–3.68 ms |
| 100,000 | 9,047 ms | 81.79–124.06 ms | 33.59–34.95 ms |

10 万条后 `du -k test.db` 为 305,356 KiB。`readelf -lW vec0.so` 的 4 个 LOAD 段均为 `0x1000` 对齐，不能将这份 x86_64 产物直接视为 16 KiB 兼容。原生程序只取行号，AppSearch 走 Android 文档接口；调用、返回负载与文件口径不同，不以比值推断端到端速度。此实验没有测量 ARM64、冷启动、峰值内存或真实模型推理。
