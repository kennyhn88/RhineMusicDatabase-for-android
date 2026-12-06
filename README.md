# RMD4A · RHINE MUSIC DATABASE for Android

**基于莱茵生命终端的音乐面板（Android 竖屏适配版 / 应用名 `莱茵音乐`）**

> [!NOTE]
> **移植与上游来源声明**：本项目基于上游 **[MikeQu223/Rhine-Music-Database](https://github.com/MikeQu223/Rhine-Music-Database)**（`v1.3.25`）针对 **Android 手机竖屏场景**进行专项适配、性能优化与功能增强（当前最新版本 **`RMD4A.V1.3.33` / Tag `v1.3.33`**）。仓库完整保留原项目 [MIT License](LICENSE) 及相关参考项目版权声明；Windows / macOS / Linux / iOS 原版发布请前往上游仓库获取。
>
> 本 Git 源码仓库**不包含**第三方音源插件目录（`MusicBridge/local-plugins/`）；Releases 发布面向 **Android（`arm64-v8a`）** 编译并实测的正式签名 APK。

本项目是对《明日方舟》特别映像「莱茵生命：访问」终端界面的非官方复刻，主力发布版本基于 **Qt 6 / QML / C++** 与内嵌 Node.js 桥接运行在 **Android 9 及以上（`arm64-v8a`，`minSdk 28`）** 设备上（自 `V1.3.33` 起 Android 应用显示名为 **`RMD4A`**，应用包名为 **`com.rmd4a.app`**；后续版本显示名改为 **`莱茵音乐`**，包名改为 **`com.kenny.rmd4a.app`**，与旧包名版本并存，需手动删除旧版）。

应用默认内置**塞壬唱片**（官网音源）与**本地音乐**管理，支持通过第三方插件扩展多平台检索、同步歌词、歌单与播放队列控制。**音质和播放取决于账号权限；本项目不提供音乐下载。**

[版本改动说明](#android-分支改动说明) · [实机预览](#界面预览) · [下载安装](#下载与安装) · [功能说明](#功能列表) · [图形能力](#图形后端与渲染能力) · [源码构建](#从源码构建android) · [上游与致谢](#参考项目与上游来源)

---

## Android 分支改动说明

相对上游 `v1.3.25` 基线，本仓库目前包含以下 Android 专项适配与功能更新（截至 **`RMD4A.V1.3.33`**）：

- **包名独立与品牌简写（`V1.3.33`）**：Android 启动器显示名调整为 **`RMD4A`**，应用包名（`applicationId`）调整为 **`com.rmd4a.app`**（可与早期 `rhine.music.database` 版本并存安装），发布包统一命名为 `RMD4A.V1.3.33-android-arm64-v8a-signed.apk`；补充 `keep.xml` 显式保留 Qt 加载器与 GeoIP 运行时反射依赖的资源表。
- **CD 细节视野与缩回自转开关（`V1.3.32` – `V1.3.33`）**：
  - 资料库 3D 卡带列将邻接 CD 细节渲染范围扩展至 **左 4 右 8（全视野）**，卡片滑出屏幕前均保持完整封面、标签与螺丝细节；
  - **设置 → 渲染设置** 新增 **CD 细节视野**，可在 `左 4 右 8（全视野）` 与 `仅显示选中 CD` 间即时切换，降低低功耗场景渲染与纹理缓存开销；
  - **设置 → 实验性功能** 新增 **缩回时保持旋转**（默认关闭），开启后正在播放的 CD 在缩回资料库时（包含选中主卡带或左 4 右 8 邻接列中的在播曲目）持续旋转内部盘片，支持重启持久化与恢复默认。
- **冷启动占用优化与默认 OpenGL ES（`V1.3.30`）**：Android 默认后端切回 OpenGL ES 3.0+ 以消除冷启动 Vulkan 探测延迟（设置内仍保留切换选项）；合并字形目录加载、改为按需惰性 SVG 解析与零拷贝 `QFile::map` 字体映射；新增资料库各栏目显示配置并启用发布密钥签名。
- **音频淡入淡出与服务增强（`V1.3.27`）**：新增切歌/暂停/恢复淡入淡出与输出增益控制；优化 `NativeScene` 与 `HUD` 响应式过渡及光学着色器表现；完善 `RhineMediaService` 前台通知与媒体焦点接管。
- **竖屏布局与渲染管线适配（`V1.3.26`）**：默认锁定 `sensorPortrait` 竖屏与单触摸代理；HUD 纯滑动跳过 3D 重绘、全屏页自动遮挡剔除；修复 `TAA` 启动崩溃与切后台表面失活假死；适配 Bilibili 等应用音视频焦点抢占后的自动恢复；补齐播放模式持久化。
- **架构实验留档（`v1.3.31-kt`）**：仓库 `android-kotlin/` 目录保留纯 Kotlin + Jetpack Compose 原生重写的实验尝试，当前正式构建与持续更新以 Qt 版本为主。

---

## 界面预览

以下为 Android 端竖屏实机截图：

<table>
  <tr>
    <td width="50%"><img src="Assets/previews/android_archive.png" alt="音乐资料库与 3D 档案" /></td>
    <td width="50%"><img src="Assets/previews/android_detail.png" alt="歌曲详情与 3D 唱片盒" /></td>
  </tr>
  <tr>
    <td align="center"><strong>音乐资料库（3D 档案）</strong></td>
    <td align="center"><strong>歌曲详情与播放控制</strong></td>
  </tr>
  <tr>
    <td width="50%"><img src="Assets/previews/android_lyrics.png" alt="同步歌词界面" /></td>
    <td width="50%"><img src="Assets/previews/android_settings.png" alt="面板设置页" /></td>
  </tr>
  <tr>
    <td align="center"><strong>同步歌词界面</strong></td>
    <td align="center"><strong>面板与音频设置</strong></td>
  </tr>
</table>

---

## 下载与安装

请前往本仓库 **[GitHub Releases](https://github.com/fsxhtvgsdjh-maker/RhineMusicDatabase-for-android/releases)** 下载对应版本的 `RMD4A.V1.3.33-android-arm64-v8a-signed.apk`（早期版本为 `RhineMusicDatabase-vX.Y.Z-android-arm64-v8a*.apk`）侧载安装。

- **系统要求**：Android 9.0（API 28）及以上、`arm64-v8a` 架构、支持 OpenGL ES 3.0+。
- **音频与保活后端**：使用 Android 原生 `MediaPlayer` 输出音频，并通过 `RhineMediaService` 前台媒体服务维护通知栏卡片、锁屏元数据与音频焦点调度。
- **包名与并存提示**：自 **`V1.3.33`** 起应用包名变为 `com.rmd4a.app`（显示名 `RMD4A`），可与早期的 `rhine.music.database` 并存安装；自 `v1.3.30` 起发布包使用统一发布密钥签名，若曾安装不同签名密钥的构建版本需先卸载旧包再安装。
- **其他平台**：Windows / macOS / Linux / iOS 安装包请前往上游仓库 **[MikeQu223/Rhine-Music-Database Releases](https://github.com/MikeQu223/Rhine-Music-Database/releases)** 下载。

---

## 功能列表

勾选表示当前 Android 版已实装可用；未勾选表示尚未提供或属于上游桌面端特性，不代表后续承诺开发。

### 音乐来源与在线检索

- [x] 内置塞壬唱片（官网曲库）与第三方来源插件扩展加载
- [x] 歌曲、专辑、歌单、歌手检索与分页浏览
- [x] 扫码、短信验证码登录与各平台账号/缓存隔离（取决于所用插件能力）
- [x] 推荐歌单、每日推荐、排行榜、新专辑、分类歌单与歌手页
- [x] 同步歌词显示、逐句滚动、点击歌词跳转、单曲时间偏移校准与离线歌词缓存
- [x] 歌曲收藏、歌单管理与评论浏览（取决于对应来源插件支持）
- [ ] 云盘、电台
- [ ] 音乐下载

### 本地音乐

- [x] 导入音频文件或递归导入本地目录并建立索引（支持 MP3、FLAC、M4A、MP4、AAC、OGG、Opus、APE、WAV、AIFF、WV、WMA、MPC）
- [x] 读取内嵌标签与同目录/内嵌封面，无标签时按「歌手 - 歌名」推断检索词
- [x] 同名 `.lrc` 与内嵌歌词优先加载，支持跨来源匹配补充封面/歌词而不修改原文件
- [x] 按歌曲、歌手、专辑与文件夹分组浏览，支持 `.rhineignore` / `.foliaignore` 过滤规则
- [x] 离线环境下已导入本地曲目、封面与歌词正常播放

### Android 面板与系统特性

- [x] 竖屏 3D 光盘盒、唱片与资料库交互动画（支持左 4 右 8 全视野 CD 细节保留、仅选中模式与缩回时保持唱片自转开关）
- [x] 列表循环、单曲循环、随机播放、顺序播放（含偏好持久化）
- [x] 资料库显示栏目自定义开关与终端渲染设置（图形后端 / 渲染分辨率 / 抗锯齿 / CD 细节视野 / 唱片旋转）
- [x] 系统状态栏 / 锁屏单色图标与媒体控制通知（上一曲 / 播放暂停 / 下一曲 / 进度拖拽）
- [x] 蓝牙/耳机断开防外放自动暂停，通话/语音/视频 app（如 Bilibili）打断后自动恢复播放
- [x] 亮色、暗色、跟随系统主题与减少动效选项
- [ ] 关联 MV 独立浮窗与桌面壁纸频谱模式（上游桌面端特性，Android 暂不启用）

---

## 图形后端与渲染能力

| 平台 | 图形后端 | 抗锯齿与后处理 |
| --- | --- | --- |
| **Android (`arm64-v8a`)** | **OpenGL ES 3.0+**（默认） / Vulkan（可选） | `FXAA`、`MSAA`、`TAA`（已适配 ES 运动矢量与格式回退）、`EASU + RCAS` |

> 上游仓库桌面与 Apple 平台支持 Vulkan / Direct3D 12（含 FSR3）/ Metal，详细说明可参见上游仓库原文档。

---

## 从源码构建（Android）

完整构建原理、环境变量与打包细节见仓库内 [docs/ANDROID.md](docs/ANDROID.md)。

### 前置依赖

- **Qt 6.12.0 Android (`android_arm64_v8a`)**：含 `qtbase`、`qtshadertools`、`qtdeclarative`、`qtsvg`、`qtmultimedia`（可按 [docs/ANDROID.md](docs/ANDROID.md) 从子模块交叉编译，或使用本地已部署的 Qt 6.12 Android kit）。
- **Android SDK & NDK**：建议 `platforms/android-36`、`build-tools/36.0.0`、`NDK` r27+。
- **JDK**：JDK 17–21（推荐 **JDK 21**，不兼容过高的 JDK 27）。
- **其他工具**：CMake 3.24+、Ninja、Python 3、Node.js / npm。
- **插件包准备**：仓库默认构建脚本 [scripts/build-android.cjs](scripts/build-android.cjs) 传入 `--plugins=netease`，若本地源码树未放置对应插件，需先自行准备 `MusicBridge/local-plugins/<id>/` 或按需调整打包参数。

### 构建命令示例

```powershell
# 1. 拉取代码并同步子模块
git clone --recurse-submodules https://github.com/fsxhtvgsdjh-maker/RhineMusicDatabase-for-android.git
cd RhineMusicDatabase-for-android
npm ci

# 2. 体检 Android 构建环境依赖
npm run build:android -- --check

# 3. 运行离线单元测试与工程校验
npm test

# 4. 构建并签名 Release APK（按本机实际路径设置环境变量）
$env:RHINE_ANDROID_QT = "<你的 Qt 6.12.0\android_arm64_v8a 路径>"
$env:ANDROID_SDK_ROOT = "<你的 Android SDK 路径>"
$env:JAVA_HOME = "<你的 JDK 21 路径>"
$env:RHINE_VERSION = "v1.3.33"
# 若存在发布密钥 Rhine-Music-Database.key 与 .password.key 将自动启用发布签名；
# 否则使用下方调试 keystore 参数（或默认工作区调试密钥）：
$env:RHINE_DEBUG_KEYSTORE = "<你的调试 keystore 路径>"
$env:RHINE_DEBUG_ALIAS = "<keystore alias>"

npm run build:android
```

打包产物位于 `output/RMD4A.V1.3.33-android-arm64-v8a-signed.apk`（调试签名为无 `-signed` 后缀），脚本会自动调用 `scripts/audit-android.py` 校验 ABI、权限清单、包名（`com.kenny.rmd4a.app`）、竖屏声明、地区表资源与签名信息。

---

## 数据与隐私

- 音乐检索、曲库与登录请求仅发送至已启用音源插件声明的对应平台接口。
- 凭据信息仅由本地 C++ 与 Node 桥接处理，保存在 Android 应用私有数据目录中，不读取其他客户端登录态；登录完全可选。
- 应用内置 `ConsentActivity` 启动隐私与跨境传输许可闸门，崩溃与会话诊断 SDK（Bugly / Microsoft Clarity）在相关地区弹窗授权前不会初始化。

---

## 参考项目与上游来源

- **[MikeQu223 / Rhine-Music-Database](https://github.com/MikeQu223/Rhine-Music-Database)**：本分支所基于的上游主项目（基线 `v1.3.25`），跨平台架构、音视频桥接与桌面/移动端底座均源自上游仓库。
- **[LBEILC / RhineLabUI](https://github.com/LBEILC/RhineLabUI)**：原界面、3D 模型与视觉场景作者，版权声明随项目保留。
- **[LyricsX](https://github.com/MxIris-LyricsX-Project/LyricsX)**：歌词获取、解析与显示分层参考。
- **[LyricsKit](https://github.com/MxIris-LyricsX-Project/LyricsKit)**：LRC、YRC、KRC 格式解析移植（`MusicBridge/lyrics-format.cjs` 保留 MPL-2.0）。
- **[Lyrimuse](https://github.com/Yudaotor/lyrimuse)**：统一时间轴、歌词同步与录音匹配思路参考。

## 声明与许可

本项目在开发与适配过程中广泛使用了 AI 辅助，仍可能存在细微问题，欢迎通过 Issue 反馈。

本项目严格保留上游 [MIT License](LICENSE) 与原作者版权声明；第三方字体、Qt、nodejs-mobile 与相关开源依赖分别遵循各自许可证并随包保留声明。

《明日方舟》、莱茵生命及其名称、标志与原作视觉设计的相关权利归各自权利人所有。本项目为非官方衍生作品，项目的 MIT 许可不代替第三方内容授权。
