# 真实 embedding 权重黑盒验收（独立于 CH41–52）

本目录新增的独立设备测试与脚本用于验证**真实建库**，不修改既有 CH41–52 的无权重
`ContextWrapper` 断言，不修改生产代码，也不把模型文件加入仓库。

## 安全与模型推入

- 所有 adb 命令只允许 `-s emulator-5582`；脚本 `real_model_probe.py` 在创建 `Device`
  前强制 `serial == "emulator-5582"`，其他 serial 直接拒绝且零 adb 调用。
- 真实权重仅从本机 `/home/umr/.cache/embeddinggemma-2-740m.litertlm` 通过
  `adb -s emulator-5582 push` 推入模拟器 `/data/local/tmp/embeddinggemma-2-740m.litertlm`，
  再复制到应用私有 `files/models/embeddinggemma-2-740m-litert-lm.litertlm`。
- 权重校验：本机、`/data/local/tmp`、应用私有路径三处 SHA-256 均必须等于
  `e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c`，
  大小 `484622336` 字节；设备端再用 instrumentation 校验文件头 `LITERTLM` 与应用私有哈希。
- 权重保留在模拟器两处路径，供生产 `OfflineManagement` 集成后直接复测；脚本不删除。
- 测试结束后由探针删除合成 MediaStore 图片并尽力 `index.clear`，不清理权重。

## 新增文件

- `app/android/app/src/androidTest/kotlin/io/github/djasdh/hermes_go/offline/OfflineRealModelDeviceTest.kt`
  - `testCpuModelCapability`：使用真实权重与既有 LiteRT-LM CPU 运行时（`EmbeddingModel`）
    验证模拟器 CPU 是否能加载模型并对合成 PNG 做图片嵌入；失败时明确报
    `CPU_MODEL_UNSUPPORTED`，不伪造通过。
  - `testRealModelHomeIndexPauseResumeIncremental`：真实 `Context`（非无权重隔离 Wrapper）
    反射调用未来 `OfflineManagement` 的关键黑盒。
- `tooling/offline_acceptance/real_model_probe.py`：仅操作 `emulator-5582` 的脚本：
  安全检查、CPU 信息采集、权重推入/三处哈希校验、权限快照与恢复、运行能力探针与黑盒探针、
  输出 JSON 报告。
- `tooling/offline_acceptance/test_real_model_probe.py`：脚本安全与解析逻辑白盒测试。

## 黑盒流程（单 instrumentation 内避免退出杀进程）

探针在同一个 instrumentation 进程中完成，不依赖宿主分阶段执行：

1. `assertEmulatorOnly` + 应用私有权重存在/大小/头/哈希校验。
2. 校验 `READ_MEDIA_IMAGES` 已授权；通过反射构造 `OfflineManagement(targetContext)`。
3. 调用 `index.clear`，独立探针直接打开 `phone-vectors.db`（`SQLiteDatabase`，不经过
   `OfflineManagement` 接口）确认 `source_type='image'` 向量基线为 0。
4. `index.configure` 启用 `image`、关闭自动增量、`batch_size=1`；向真实 MediaStore
   插入 6 张合成 PNG（红/绿/蓝/黄/青/紫，分别纯色、棋盘、斜纹、横纹、竖纹、斜格），
   等待 MediaStore 可查询到 6 张。
5. 调用 `index.sync(sources=["image"], limit=1)` 启动真实索引；随后在 instrumentation
   内通过 `UiAutomation.executeShellCommand("input keyevent KEYCODE_HOME")` 发送 Home，
   并用 `dumpsys activity activities` 断言目标应用不再处于 `ResumedActivity`。
6. 独立探针持续读取 `phone-vectors.db` 的 `vectors` 表 `source_type='image'` 行数，
   等待 Home 后已持久化向量数量增长。
7. `index.pause` 后等待并再次独立统计，断言暂停期间向量数量不增长；`index.resume`
   后再次 `index.sync`，等待 6 张图片的向量全部持久化（至少 6 条、至少 6 个独立来源）。
8. 重新 `index.configure` 打开 `auto_incremental=true`；插入第 7 张橙色棋盘 PNG，
   **不调用 `index.sync`**，等待独立探针看到第 7 条 `source_type='image'` 向量持久化。
9. `finally` 删除 7 张 MediaStore 合成图片并尽力暂停/清空索引；写入诊断
   `files/offline-real-model/blackbox-result.txt`。

持久化向量契约：生产 `OfflineManagement` 索引结果落在
`context.getDatabasePath("phone-vectors.db")` 的 `vectors` 表，图片来源行
`source_type = 'image'`（与既有 M03 `VectorStore` / `SearchActions` 一致）。

## 当前真实验证结果（2026-12-19）

本轮已在隔离模拟器 `emulator-5582`（Android 16 / API 36 / x86_64）执行：

```bash
cd app/android
./gradlew --offline :app:assembleX64DebugAndroidTest --console=plain
adb -s emulator-5582 install -r app/build/app/outputs/apk/androidTest/x64/debug/app-x64-debug-androidTest.apk

cd /home/umr/.cache/hginfra-qd
python3 -B tooling/offline_acceptance/real_model_probe.py \
  --serial emulator-5582 \
  --report /tmp/opencode/qd-offline-acceptance/real-model-report.json
```

结果：

- 权重推入与哈希：本机、`/data/local/tmp`、应用私有路径三处 SHA-256 完全一致。
- 模拟器 CPU：`x86_64`，flags 含 `avx`、`f16c`、`sse4_1/2`，不含 `avx2`；
  `MemTotal` 约 2.0 GB。
- **CPU 模型支持结论：支持**（`testCpuModelCapability` PASS）：
  - 后端 `CPU`，模型 `embeddinggemma-2-740m-litert-lm`，可用模态 `text,image,audio`
  - 维度 `768`，加载约 `1831 ms`，合成 PNG 图片嵌入约 `2432 ms`
  - 向量 768 维、归一化范数 `1.0000000139`、全有限且非零
- **黑盒 RED**（`testRealModelHomeIndexPauseResumeIncremental` FAIL）：
  - 依赖缺口：`io.github.djasdh.hermes_go.offline.OfflineManagement` 尚未实现，
    应用 APK/测试 APK dex 中不存在该类，反射构造时 `ClassNotFoundException`。
  - 因此 6 张真实 MediaStore 图片索引、Home 后向量增长、暂停恢复、自动增量尚未进入执行；
    探针记录 `cleanup_fixtures_remaining=0`，没有伪造通过。
- 权重已保留在模拟器 `/data/local/tmp/embeddinggemma-2-740m.litertlm` 与应用私有
  `files/models/embeddinggemma-2-740m-litert-lm.litertlm`，供 `OfflineManagement`
  集成后直接复测。
