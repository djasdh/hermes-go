# 第三方声明（Third-Party Notices）

### Hermes Agent（MIT）

`third_party/hermes-desktop/` 和 `third_party/hermes-shared/` 来自 [Hermes Agent 446e305f](https://github.com/NousResearch/hermes-agent/tree/446e305fe5508432c6980f06e43d92dab74d0ba0/apps)，用于 Node Bridge 的会话协议、事件处理和恢复。`bridge/scripts/record-desktop.mts` 的测试场景取自同版 Desktop 测试。提取方式及变更见对应目录的 `NOTICE.md`。

Node Bridge 的 GPT-Live 会话、文本处理与委托逻辑同样来自上述锁定版 Hermes Desktop。应用内许可见 `app/lib/licenses.dart`。

```text
MIT License

Copyright (c) 2025 Nous Research

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 富文本渲染（Mermaid / re_highlight / flutter_math_fork 等）

| 项 | 内容 |
|---|---|
| Mermaid | `app/assets/web/mermaid/mermaid.min.js` 来自 [mermaid-js/mermaid](https://github.com/mermaid-js/mermaid) v13.0.0，MIT，Copyright (c) 2014 - 2026 Knut Sveidqvist；完整许可见 `app/assets/web/mermaid/MERMAID_LICENSE`。离线渲染，不访问网络。 |
| re_highlight | `re_highlight: 0.0.3`，[reqable/re-highlight](https://github.com/reqable/re-highlight)，MIT，Copyright (c) 2024 Reqable。用于代码块语法高亮。 |
| flutter_math_fork | `flutter_math_fork: 0.7.4`，[simpleclub/flutter_math_fork](https://github.com/simpleclub/flutter_math_fork)，Apache-2.0。用于 LaTeX 公式排版。 |
| flutter_markdown_plus / markdown | `flutter_markdown_plus: 1.1.0`（BSD-3-Clause）与 `markdown: 7.4.0`（BSD-3-Clause），Flutter/Dart 官方生态包。用于 Markdown 解析与渲染。 |
| url_launcher | `url_launcher: 6.3.3`，Flutter 官方插件，BSD-3-Clause。用于打开外部链接。 |

## flutter_webrtc（MIT）与 WebRTC（BSD-3-Clause）

| 项 | 内容 |
|---|---|
| 依赖 | `flutter_webrtc: 1.8.0`（含传递依赖 `webrtc_interface 1.6.0`、`dart_webrtc 1.9.0`） |
| 项目 | flutter_webrtc，https://github.com/cloudwebrtc/flutter-webrtc |
| 许可 | MIT，Copyright (c) 2018 湖北捷智云技术有限公司 |
| 第三方声明 | `NOTICE`：`SimulcastVideoEncoderFactoryWrapper.kt` 遵循 Apache License 2.0（Copyright 2017 Lyo Kato；Copyright 2017-2021 Shiguredo Inc.）；部分代码来自 react-native-webrtc（MIT，Copyright (c) 2015 Howard Yang） |
| Android 原生 | `io.github.webrtc-sdk:android:150.7871.10`（Google WebRTC） |
| WebRTC 许可 | BSD-3-Clause，Copyright (c) 2011, The WebRTC project authors |
| 音频路由 | [AudioSwitch](https://github.com/davidliu/audioswitch/tree/039a35aefab7747c557242fa216c9ea11743b604)，Apache-2.0，Copyright 2020 Twilio, inc. |

用途：`app/lib/runtime/live_media_host.dart` 负责本机麦克风采集、远端音频播放与 `oai-events` DataChannel，经 Node Bridge 转发信令与文本消息；音频不经过 Node。完整许可文本见 `app/assets/licenses/flutter_webrtc_LICENSE.txt`、`app/assets/licenses/flutter_webrtc_NOTICE.txt`、`app/assets/licenses/webrtc-150.7871.10.md`，应用内也已登记。

### Phase（MIT，作者授权）

| 项 | 内容 |
|---|---|
| 项目 | Phase，https://github.com/CikeSeven/phase （基于提交 `c209f6f`） |
| 版权人 | Copyright (c) 2026 CikeSeven |
| 许可 | MIT：作者授权本项目按 MIT 许可使用 |
| 用途 | 手机操控：无障碍读屏与操作、控制浮层，以及「不打扰模式」的特权虚拟屏 |

上游路径前缀为 `android/app/src/main/kotlin/app/xiangyue/phase/`；本仓库路径前缀为 `app/android/app/src/main/kotlin/io/github/djasdh/hermes_go/phone/`。

| 本仓库文件 | 上游来源 |
|---|---|
| `a11y/Actuator.kt` | `accessibility/AccessibilityDriver.kt`、`vision/VisualDriver.kt` |
| `a11y/ControlOverlay.kt` | `accessibility/TaskOverlay.kt` |
| `a11y/MainScreenDriver.kt` | `accessibility/AccessibilityDriver.kt` |
| `a11y/PhoneA11yService.kt` | `accessibility/PhaseAccessibilityService.kt` |
| `a11y/ScreenShooter.kt` | `vision/VisualDriver.kt` |
| `background/PrivilegedDisplayCore.kt` | `shizuku/ShizukuDeviceService.kt`、`DisplayTextConnection.kt`、`DisplayTextInput.kt` |
| `background/PrivilegedDisplayEntry.kt` | `shizuku/ShizukuDeviceService.kt` |
| `background/PrivilegedProtocol.kt` | 失败原因码集合 |
| `background/ShizukuStarter.kt` | `shizuku/ShizukuConnection.kt` |
| `app/android/app/src/main/res/xml/phone_accessibility_service.xml` | `accessibility_service.xml` |
| `a11y/ImageObservation.kt` | Phase 的视觉观察与截图路径 |
| `app/android/app/src/main/res/xml-v33/phone_accessibility_service.xml` | `accessibility_service.xml`（API 33 变体） |

声明原文：

```text
Portions of the phone control feature are derived from Phase
(https://github.com/CikeSeven/phase), Copyright (c) 2026 CikeSeven,
used under the MIT License with the author's permission.
```

### PiPilot（MIT）

| 项 | 内容 |
|---|---|
| 项目 | PiPilot，https://github.com/CikeSeven/pi_pilot |
| 版权人 | Copyright (c) 2026 CikeSeven |
| 许可 | MIT |
| 用途 | 通用组件与主题的结构和部分实现 |

### DSHA（MIT）

后台操控的 `phone/background/PrivilegedDisplayEntry.kt` 包含来自 [DSHA](https://github.com/DSH-APP/DSHA) 的 `app_process` 入口。

## 界面与通用组件

- `app/lib/ui/fx/`、`app/shaders/fx/` 包含来自 [Libraries.dev](https://github.com/Jakubantalik/Libraries.dev) 的移植（MIT，提交 `387b049`）。其中 `metal_liquid.frag` 包含 [Paper Shaders](https://github.com/paper-design/shaders) 0.0.80 的 liquidMetal 移植（Copyright (c) Paper Design, Inc.，Apache-2.0），NOTICE 随应用登记。
- `app/lib/diagnostics/secret_mask.dart` 的凭据识别源于 DeepSeek（MIT），修改了扫描方式。
- 无障碍浮层收起图标使用 [Phosphor Icons](https://phosphoricons.com) 的路径（MIT）。
- JetBrains Mono（Copyright 2020 The JetBrains Mono Project Authors）按 SIL OFL 1.1 分发，全文见 `app/assets/fonts/OFL.txt`。

## Android 原生依赖

以下库作为 Gradle 依赖打包进 APK，未复制进源码。

| 库 | 版本 | 许可 | 版权人 | 用途 |
|---|---|---|---|---|
| Shizuku-API（`dev.rikka.shizuku:api`、`provider`） | 13.1.5 | MIT | Copyright (c) 2021 RikkaW | 不打扰模式经 Shizuku 获得 shell 权限 |
| libadb-android | 3.1.1 | Apache-2.0（GPL-3.0-or-later 与 Apache-2.0 双许可，按 Apache-2.0 使用） | Copyright 2021 Muntashir Al-Islam | 无线调试配对、ADB 协议与 mDNS |
| spake2-android（libadb-android 的依赖） | 2.2.1 | LGPL-3.0 | Copyright 2021 Muntashir Al-Islam | 无线调试配对的 SPAKE2 |
| Conscrypt（`org.conscrypt:conscrypt-android`） | 2.8.0 | Apache-2.0 | Copyright 2016 The Android Open Source Project | libadb 的 TLS；NOTICE 原文见文末 |
| Bouncy Castle（`bcprov`、`bcpkix-jdk15to18`） | 1.81 | Bouncy Castle Licence（MIT 条款） | Copyright (c) 2000-2023 The Legion of the Bouncy Castle Inc. | 自签名 ADB 客户端证书 |

## 许可证全文

### MIT License

适用于以下版权声明：

```text
Copyright (c) 2026 CikeSeven                                   (PiPilot)
Copyright (c) 2026 Jakub Antalik                               (Libraries.dev)
Copyright (c) 2026 DeepSeek                                    (secret_mask.dart)
Copyright (c) 2023 Phosphor Icons                              (Phosphor Icons)
Copyright (c) 2026 CikeSeven                                   (Phase)
Copyright (c) 2026 qiannianhuanxiang                           (DSHA)
Copyright (c) 2021 RikkaW                                      (Shizuku-API)
```

```text
MIT License

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

### Apache License 2.0

适用于 libadb-android、Conscrypt、Paper Shaders。

```text
                                 Apache License
                           Version 2.0, January 2004
                        http://www.apache.org/licenses/

   TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION

   1. Definitions.

      "License" shall mean the terms and conditions for use, reproduction,
      and distribution as defined by Sections 1 through 9 of this document.

      "Licensor" shall mean the copyright owner or entity authorized by
      the copyright owner that is granting the License.

      "Legal Entity" shall mean the union of the acting entity and all
      other entities that control, are controlled by, or are under common
      control with that entity. For the purposes of this definition,
      "control" means (i) the power, direct or indirect, to cause the
      direction or management of such entity, whether by contract or
      otherwise, or (ii) ownership of fifty percent (50%) or more of the
      outstanding shares, or (iii) beneficial ownership of such entity.

      "You" (or "Your") shall mean an individual or Legal Entity
      exercising permissions granted by this License.

      "Source" form shall mean the preferred form for making modifications,
      including but not limited to software source code, documentation
      source, and configuration files.

      "Object" form shall mean any form resulting from mechanical
      transformation or translation of a Source form, including but
      not limited to compiled object code, generated documentation,
      and conversions to other media types.

      "Work" shall mean the work of authorship, whether in Source or
      Object form, made available under the License, as indicated by a
      copyright notice that is included in or attached to the work
      (an example is provided in the Appendix below).

      "Derivative Works" shall mean any work, whether in Source or Object
      form, that is based on (or derived from) the Work and for which the
      editorial revisions, annotations, elaborations, or other modifications
      represent, as a whole, an original work of authorship. For the purposes
      of this License, Derivative Works shall not include works that remain
      separable from, or merely link (or bind by name) to the interfaces of,
      the Work and Derivative Works thereof.

      "Contribution" shall mean any work of authorship, including
      the original version of the Work and any modifications or additions
      to that Work or Derivative Works thereof, that is intentionally
      submitted to Licensor for inclusion in the Work by the copyright owner
      or by an individual or Legal Entity authorized to submit on behalf of
      the copyright owner. For the purposes of this definition, "submitted"
      means any form of electronic, verbal, or written communication sent
      to the Licensor or its representatives, including but not limited to
      communication on electronic mailing lists, source code control systems,
      and issue tracking systems that are managed by, or on behalf of, the
      Licensor for the purpose of discussing and improving the Work, but
      excluding communication that is conspicuously marked or otherwise
      designated in writing by the copyright owner as "Not a Contribution."

      "Contributor" shall mean Licensor and any individual or Legal Entity
      on behalf of whom a Contribution has been received by Licensor and
      subsequently incorporated within the Work.

   2. Grant of Copyright License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      copyright license to reproduce, prepare Derivative Works of,
      publicly display, publicly perform, sublicense, and distribute the
      Work and such Derivative Works in Source or Object form.

   3. Grant of Patent License. Subject to the terms and conditions of
      this License, each Contributor hereby grants to You a perpetual,
      worldwide, non-exclusive, no-charge, royalty-free, irrevocable
      (except as stated in this section) patent license to make, have made,
      use, offer to sell, sell, import, and otherwise transfer the Work,
      where such license applies only to those patent claims licensable
      by such Contributor that are necessarily infringed by their
      Contribution(s) alone or by combination of their Contribution(s)
      with the Work to which such Contribution(s) was submitted. If You
      institute patent litigation against any entity (including a
      cross-claim or counterclaim in a lawsuit) alleging that the Work
      or a Contribution incorporated within the Work constitutes direct
      or contributory patent infringement, then any patent licenses
      granted to You under this License for that Work shall terminate
      as of the date such litigation is filed.

   4. Redistribution. You may reproduce and distribute copies of the
      Work or Derivative Works thereof in any medium, with or without
      modifications, and in Source or Object form, provided that You
      meet the following conditions:

      (a) You must give any other recipients of the Work or
          Derivative Works a copy of this License; and

      (b) You must cause any modified files to carry prominent notices
          stating that You changed the files; and

      (c) You must retain, in the Source form of any Derivative Works
          that You distribute, all copyright, patent, trademark, and
          attribution notices from the Source form of the Work,
          excluding those notices that do not pertain to any part of
          the Derivative Works; and

      (d) If the Work includes a "NOTICE" text file as part of its
          distribution, then any Derivative Works that You distribute must
          include a readable copy of the attribution notices contained
          within such NOTICE file, excluding those notices that do not
          pertain to any part of the Derivative Works, in at least one
          of the following places: within a NOTICE text file distributed
          as part of the Derivative Works; within the Source form or
          documentation, if provided along with the Derivative Works; or,
          within a display generated by the Derivative Works, if and
          wherever such third-party notices normally appear. The contents
          of the NOTICE file are for informational purposes only and
          do not modify the License. You may add Your own attribution
          notices within Derivative Works that You distribute, alongside
          or as an addendum to the NOTICE text from the Work, provided
          that such additional attribution notices cannot be construed
          as modifying the License.

      You may add Your own copyright statement to Your modifications and
      may provide additional or different license terms and conditions
      for use, reproduction, or distribution of Your modifications, or
      for any such Derivative Works as a whole, provided Your use,
      reproduction, and distribution of the Work otherwise complies with
      the conditions stated in this License.

   5. Submission of Contributions. Unless You explicitly state otherwise,
      any Contribution intentionally submitted for inclusion in the Work
      by You to the Licensor shall be under the terms and conditions of
      this License, without any additional terms or conditions.
      Notwithstanding the above, nothing herein shall supersede or modify
      the terms of any separate license agreement you may have executed
      with Licensor regarding such Contributions.

   6. Trademarks. This License does not grant permission to use the trade
      names, trademarks, service marks, or product names of the Licensor,
      except as required for reasonable and customary use in describing the
      origin of the Work and reproducing the content of the NOTICE file.

   7. Disclaimer of Warranty. Unless required by applicable law or
      agreed to in writing, Licensor provides the Work (and each
      Contributor provides its Contributions) on an "AS IS" BASIS,
      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
      implied, including, without limitation, any warranties or conditions
      of TITLE, NON-INFRINGEMENT, MERCHANTABILITY, or FITNESS FOR A
      PARTICULAR PURPOSE. You are solely responsible for determining the
      appropriateness of using or redistributing the Work and assume any
      risks associated with Your exercise of permissions under this License.

   8. Limitation of Liability. In no event and under no legal theory,
      whether in tort (including negligence), contract, or otherwise,
      unless required by applicable law (such as deliberate and grossly
      negligent acts) or agreed to in writing, shall any Contributor be
      liable to You for damages, including any direct, indirect, special,
      incidental, or consequential damages of any character arising as a
      result of this License or out of the use or inability to use the
      Work (including but not limited to damages for loss of goodwill,
      work stoppage, computer failure or malfunction, or any and all
      other commercial damages or losses), even if such Contributor
      has been advised of the possibility of such damages.

   9. Accepting Warranty or Additional Liability. While redistributing
      the Work or Derivative Works thereof, You may choose to offer,
      and charge a fee for, acceptance of support, warranty, indemnity,
      or other liability obligations and/or rights consistent with this
      License. However, in accepting such obligations, You may act only
      on Your own behalf and on Your sole responsibility, not on behalf
      of any other Contributor, and only if You agree to indemnify,
      defend, and hold each Contributor harmless for any liability
      incurred by, or claims asserted against, such Contributor by reason
      of your accepting any such warranty or additional liability.

   END OF TERMS AND CONDITIONS
```

### NOTICE：Conscrypt 2.8.0（原文照录）

```text
Copyright 2016 The Android Open Source Project

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.

-----------------------------------------------------------------------
This product contains a modified portion of `Netty`, a configurable network
stack in Java, which can be obtained at:

  * LICENSE:
    * licenses/LICENSE.netty.txt (Apache License 2.0)
  * HOMEPAGE:
    * http://netty.io/

This product contains a modified portion of `Apache Harmony`, modular Java runtime,
which can be obtained at:

  * LICENSE:
    * licenses/LICENSE.harmony.txt (Apache License 2.0)
  * HOMEPAGE:
    * https://harmony.apache.org/
```

### Bouncy Castle Licence

```text
Copyright (c) 2000-2023 The Legion of the Bouncy Castle Inc. (https://www.bouncycastle.org)

Permission is hereby granted, free of charge, to any person obtaining a copy of this software
and associated documentation files (the "Software"), to deal in the Software without restriction,
including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense,
and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
subject to the following conditions:

The above copyright notice and this permission notice shall be included in all copies or substantial
portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED,
INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR
PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
```


spake2-android 的 LGPL-3.0 及 GPL-3.0 全文随应用分发，见 `app/lib/licenses.dart`。

## Google ML Kit Text Recognition (Chinese)

Google ML Kit Text Recognition (Chinese)
com.google.mlkit:text-recognition-chinese:16.0.1

This bundled Google SDK is subject to the Google ML Kit terms:
https://developers.google.com/ml-kit/terms
Android SDK data disclosure:
https://developers.google.com/ml-kit/android-data-disclosure

Recognition runs on-device. Screenshots and recognized text are not sent to
Google by this SDK. The SDK collects usage statistics such as device model,
app version and processing time.

Local recognition is enabled by default. While off, recognition requests do not
trigger SDK loading or initialization. Turning it off prevents new recognition,
but does not uninstall
the SDK or promise to clear or stop sending previously accumulated SDK statistics.
The Apache 2.0 license for documentation sample code is not the license for
this SDK binary. This notice does not replace Google's SDK terms.
