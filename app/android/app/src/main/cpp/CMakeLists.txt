cmake_minimum_required(VERSION 3.22.1)
project(hermes_vec LANGUAGES C)

# 使用扩展 ABI，由 AndroidX 提供 SQLite，避免再链接一份数据库引擎。
add_library(hermes_vec SHARED ../../../../../../third_party/sqlite-vec/sqlite-vec.c)
target_link_libraries(hermes_vec PRIVATE m)
target_link_options(hermes_vec PRIVATE "-Wl,-z,max-page-size=16384")
