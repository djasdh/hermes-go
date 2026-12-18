# Android sqlite-vec 扩展

- `sqlite-vec.c`、`sqlite-vec.h` 原样取自 [v0.1.9 官方合并源码](https://github.com/asg017/sqlite-vec/releases/tag/v0.1.9) 的 `sqlite-vec-0.1.9-amalgamation.zip`，归档 SHA-256 `b87cdda12112657ba5ab8842f0088a4090982eaf41f22b2bd6d495b81765a8c9`。上游 MIT 或 Apache-2.0，本项目选择 Apache-2.0，见 `notices/licenses/sqlite-vec/LICENSE-APACHE`。
- `sqlite3.h`、`sqlite3ext.h` 原样取自 [SQLite 3.50.4](https://www.sqlite.org/2025/sqlite-amalgamation-3500400.zip)，归档 SHA-256 `1d3049dd0f830a025a53105fc79fd2ab9431aea99e137809d064d8ee8356b032`，[公共领域](https://sqlite.org/copyright.html)。只作为编译时扩展头文件使用。
- Android NDK 按 APK ABI 编译 `libhermes_vec.so`；运行时 SQLite 由 AndroidX `sqlite-bundled` 提供。更新时重新验证两个 ABI 的 LOAD 段对齐、旧库查询和设备测试。
