# AGENTS.md

给在本仓库工作的 AI 代理（Codex / Claude / 其他）的项目须知。**先读这一页，再读 `CONTEXT.md`（领域术语表）和 `docs/branches.md`（分支拓扑）。**

---

## 1. 项目是什么

AM++ 是一个针对 **Apple Music Android**（`com.apple.android.music`）的 **Xposed / LSPosed 模块**，用 Kotlin Multiplatform + Gradle 构建。功能包括：地区元数据替换、歌词来源与翻译、音译（罗马音）与逐词语音、玻璃/平板 UI 适配、插件运行时、以及 7.0.3-1626 上的**换行弹簧位移**（歌词效果）。

- 目标 App 的类名、方法名都经过混淆，**每个目标符号都必须能独立报告「找到 / 缺失 / 歧义」**，禁止「静默取第一个匹配」。
- 适配知识按**精确版本 profile** 记录（`host-applemusic/src/main/resources/host-profiles/`）：当前 **12 个精确 profile / 880 个目标**，最新为 `7.0.3-1626.json`。不要写「对所有版本通用」的猜测。

---

## 2. 模块与依赖方向

```
:app                 模块入口（Xposed 安装、设置界面、插件宿主）
:core                纯 JVM：配置 schema、歌词解析/转换、在线源、LLM 客户端、缓存
:host-api            宿主无关的 host 接口
:host-applemusic     Apple Music 适配层（hook、反射、原生模型交付、UI surface）
:hook-runtime        hook 基础设施（ModernXposedRuntime 等）
:glass / :backdrop   玻璃与背景渲染
:plugin-api / :plugin-runtime  插件
```

依赖方向：`:app → :host-applemusic → :core`，`:core` **不得**依赖任何 Android 或 Xposed API。

---

## 3. 构建与验证

**本机（1.8 GiB RAM）跑不了 Gradle**——`gradle.properties` 里 `-Xmx2048m` 已超过物理内存。所有构建交给 GitHub Actions：

```bash
bin/ampp-ci.sh build      # 推送当前 HEAD → 触发 CI → 等结果 → 下载 debug APK
bin/ampp-ci.sh logs       # 看最近一次失败的关键日志
bin/ampp-ci.sh watch      # 盯某次运行
```

- token 在 `.secrets/gh-token`；
- CI 由 `push` 与 `pull_request` 触发（`.github/workflows/build.yml`），也支持 `workflow_dispatch`；
- 产物名 `AM-plus-plus-debug`，出包后**必须删除被它取代的旧 APK**。

**每次改完必须跑的闸门**：

```bash
python3 scripts/verify-architecture.py     # 模块依赖 / 语义 API / 功能与设置边界
python3 scripts/verify-profile-data.py     # profile 数据完整性（12 profile / 880 targets）
python3 scripts/verify-host-profile.py <apk> --version-name 7.0.3 --version-code 1626
```

`:core` 里**禁止** `import android.*` / `import androidx.*` / `import io.github.libxposed.*` / `import java.lang.reflect.*`。

---

## 4. 硬性代码约定

这些是踩过坑之后定下来的，**不要违反**：

1. **绝不写 `view.tag`**——DataBinding 拥有它，写入会抛 `IllegalArgumentException: The tag for ... is invalid`，直接闪退。需要按 view 记状态时用 `WeakHashMap<View, …>`。
2. **读音行的位置只能有一个写入点**：`LyricsPronunciationRowCentring.applyReadingOffset`（`translationX` / `offsetLeftAndRight`）。
3. **换行弹簧的 `translationY` 只能由弹簧轨道写**（`LyricLineSpringTracks`）；其它路径只读，不得直接改行位移。
4. **跨模块不能访问 `internal`**：`:app` 要用 `:host-applemusic` 里的 hook 能力时，在 host 侧加**窄门面**，不要把实现对象改成 public。
5. **播放路径禁止网络 / 磁盘 IO**：所有请求放在后台队列，播放时只读内存缓存。
6. **hook 里的任何新调用点都要能被"失败"吞掉**：`runCatching` + 一行日志，绝不允许把宿主 App 打崩。
7. **日志**：
   - 高频 trace 用常量开关包住，默认零输出；
   - 诊断行要有固定 tag（`AMPP-LineSpring` / `AMPP-Interlude` / `AMPP-Centring` / `AMPP-Meta` …），且**限流**；
   - 走 `ModernXposedRuntime::log` 时同时镜像到 `android.util.Log`，否则 `adb logcat` 看不到。

---

## 5. 分支与发布

完整拓扑看 `docs/branches.md`。要点：

| 分支 | 作用 |
| --- | --- |
| `main` | 与上游同步，**不要直接提交功能** |
| `integ/all-features` | 集成所有功能，**真机包从这里出** |
| `feat/region-port` | 旧版本线（6.5.3 等） |

- 功能分支做完 → 合进 `integ/all-features`；合完删分支前**打备份 tag**（`backup/<branch>`）；
- `feat/lyric-line-transition` 有 13 个提交**按决定未合并**，不要擅自并入；
- `automix-lab` 是独立的 AutoMix 试听 App（orphan 分支），与本仓库无共同历史。

---

## 6. 测试

- 纯 JVM 逻辑测试放 `:core/src/jvmTest`；Android/host 相关放 `:host-applemusic/src/test`（Robolectric）。
- **不要写"断言源码文本"的测试**（`source.contains("...")` 之类）——随重构必红，测行为不测形状。
- Robolectric 首次运行会从 Maven 下载依赖，CI 偶发 `MavenArtifactFetcher` 失败属网络抖动，**重跑即可**。

---

## 7. 常见坑

| 现象 | 原因 / 处理 |
| --- | --- |
| `adb logcat -s <tag>` 什么都看不到 | 日志没镜像到 `android.util.Log` |
| 闪退，栈顶是 `android.util.Log.i` + 自己的函数 | 极可能是**无限递归**（helper 调 slot，slot 又调 helper） |
| `IllegalArgumentException: The tag for ... is invalid` | 写了 `view.tag` |
| `Cannot access 'object ...': it is internal` | 跨模块访问了 internal，加门面 |
| CI 挂在 `MavenArtifactFetcher.java:130` | Robolectric 下载抖动，重跑 |
| `CONFIG_SCHEMA_VERSION` 改动后大量测试红 | 有测试硬编码了版本号或全量 golden map，改成引用常量并补新键；当前版本 **29** |

---

## 8. 提交习惯

- 一个提交只做一件事；提交信息用 `type(scope): 说明`（`feat`/`fix`/`refactor`/`test`/`chore`）；
- **不要提交**：`.work/`（分析草稿）、截图、APK、`.secrets/`；
- 改完跑 `verify-architecture.py`；能本地验证的跑对应单测；
- 推送后确认 CI 绿，再出包验收。

---

## 9. 与用户协作

- 用户要的是**真机可验证的结果**，不是"我认为它能工作"——结论尽量给可观测证据（日志行、APK、测试数）。
- 报告失败时**如实说哪一步没做到**，不要用"应该没问题"糊过去。
- 涉及取舍（体积、请求量、默认值）时，先给选项 + 推荐 + 理由，由用户拍板。
