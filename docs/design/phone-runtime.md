# Android 手机操控：本地执行计划

`PhonePlanParser` 解析 `steps`，`PhoneInterpreter` 顺序执行。`PhoneCore` 负责操作调度，授权仍由 Android 宿主的 `SafetyGate` 和 `UserGate` 决定。主屏由无障碍服务提供，后台屏使用独立显示与连接。不同屏幕的观测和目标编号不可混用。

以下是原生层的输入示例。`PhonePlanParserTest.everyDocumentedJsonPlanParses` 在 JVM 上逐段解析，只验证输入契约，不执行设备操作。示例包名为占位值。

## 打开、搜索与收集

```json
{
  "steps": [
    {"do": "open", "app": "com.example.shop"},
    {"do": "tap", "on": {"text": "搜索", "role": "input"}},
    {"do": "type", "text": "无线降噪耳机", "submit": true,
     "expect": {"exists": {"text": "综合", "role": "tab"}}},
    {"do": "tap", "on": {"text": "以后再说"}, "optional": true},
    {"do": "collect", "on": {"role": "list"}, "max_pages": 3}
  ]
}
```

## 读取并在列表中停止

```json
{
  "steps": [
    {"do": "read"},
    {"do": "collect", "on": {"role": "list"}, "max_pages": 5, "until": "结束"}
  ]
}
```

## 指定后台屏并等待页面变化

```json
{
  "screen": "background",
  "steps": [
    {"do": "open", "app": "com.example.notes", "expect": {"app": "com.example.notes"}},
    {"do": "tap", "on": {"text": "更多", "role": "button"}, "long": true},
    {"do": "scroll", "dir": "down", "on": {"role": "list"}},
    {"do": "key", "key": "back"},
    {"do": "wait", "until": {"gone": {"text": "加载中"}}, "timeout_ms": 5000},
    {"do": "read"}
  ]
}
```

## 使用观测 ID 或控件属性定位

```json
{
  "steps": [
    {"do": "tap", "on": {"screen": "s7", "id": 12}},
    {"do": "tap", "on": {"text": "路线", "role": "button",
      "in": {"text": "科技园店", "view_id": "com.example.map:id/row"}}},
    {"do": "tap", "on": {"desc": "关闭", "role": "button", "index": 0}}
  ]
}
```

## 验证输入及组合条件

```json
{
  "steps": [
    {"do": "type", "on": {"role": "input", "view_id": "com.example.notes:id/title"},
     "text": "例会", "expect": {"text_equals": {
       "on": {"role": "input", "view_id": "com.example.notes:id/title"}, "text": "例会"}}},
    {"do": "wait", "until": {"all": [
      {"app": "com.example.notes"},
      {"any": [{"exists": {"text": "已保存"}}, {"changed": true}]}
    ]}}
  ]
}
```
