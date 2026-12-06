# 交接文档 · RMDKOTLIN（android-kotlin）

> 更新时间：2026-12-06 11:56
> 工作区：`E:/antigravity/upstream-v1.3.25/android-kotlin`（仓库根 `E:/antigravity/upstream-v1.3.25`）

---

## 1. 当前状态一句话

RMDKOTLIN V1.1.4 正式版已签名出包（V1.0.0 曾在真机验证通过；V1.1.1 ~ V1.1.4 已在 MuMu 模拟器验证、尚未上真机）；
**下一步是 Vulkan 后端（尚未开始，有架构前提待决策）与背景架降级着色（见 4.3）**。

---

## 2. 本轮已完成

### 2.0 V1.1.4（2026-12-06）

- **快速拖动 3D 场景切换歌单卡顿（已修复）**：拖动时每跨一格都会触发一次 `loadAndPlayTrack`（网络解析播放地址 + 两张标签位图），
  并让封面预取 effect 重启（一轮约 43 次）；渲染器又在一帧内把封面 / 标签队列全部上传完（`texImage2D` + `glGenerateMipmap`），
  同一张封面位图还会被反复重传。
- **修法**：渲染器按封面键记录已上传位图的弱引用，重复投递不再重传；每帧最多上传 2 张封面、生成 2 张标签，
  队列没清空就主动要下一帧。宿主侧 `onCellChanged` 不再逐格解析曲目，改为停手 160 ms 后按当前栏与选中项解析一次
  （点击卡片时取消待定加载）；选中音效节流 70 ms；封面预取在同步栏位后延迟 120 ms 形成防抖。
- **实测**（MuMu，同一组 8 次横滑）：拖动中 HUD 帧率由 59 / 23 / 41 / 57 FPS 变为 59 / 60 / 61 / 60 FPS；
  停手后回到 0 FPS；点击卡片仍立即播放；封面与标签正常。
- 全量单测 95 项 0 失败；改动文件见 7.2。
### 2.0 V1.1.3（2026-12-06）

- **资料库一选项一列 CD**：`ui/RhineTheme.kt` 的 `ArchiveSlotKey` 带 `archiveLane`（搜索 0 / 喜欢 1 / 每日 2 / 雷达 3 / 专辑 4），
  `MainActivity.kt` 改用固定列模型 `sceneColumns` / `columnSpecs` / `liveSceneColumns`，`archiveTracks = tracksForTab(activeArchiveTab)`。
  模拟器实测切换 5 个选项时机架区域像素差 21.1%–25.9%（改动前 4.3%–7.5%），UI 区域差 0.0%。
- **闲置 0 FPS / 后台停渲染**：`RENDERMODE_WHEN_DIRTY` + `onInvalidate` / `needsFrame()`，环境量静止冻结、相机收敛按位移判定；
  `OpticalArchiveView` 的失效回调改为实例字段，`onPause` 不解绑（暂停态 `requestRender()` 只置位，解绑会掐断续帧链），
  `onDetachedFromWindow` 按 `===` 身份比对解绑；开屏时钟改跟墙钟（`bootDt` 上限 1.0 秒/帧）。
  实测前台暂停播放 HUD 0 FPS、GLThread / RenderThread 0.0%；HOME 后台同样 0.0%。
- **启动不默认续播**：先建后拆的启动顺序下旧逻辑会漏判。现在延迟 400 ms 后按「存活实例数 ≤ 1 且最近一次销毁不是配置变更」判定，
  再比较服务侧 `lastPlayReadyAtMs` 与 `uiDestroyedAtMs`，命中则 `RhineMediaService.pauseLegacyPlayback(...)` 淡出后暂停。
  实测播放中销毁界面重开，`dumpsys media_session` 由 `state=3` 变 `state=2`。
- **切回前台后 3D 整屏拉花（已修复）**：EGL 上下文重建时 `onSurfaceCreated` 漏重置 HDR 离屏 FBO 句柄，
  `rebuildHdrFbo` 见 `fboId != 0` 且尺寸相同就直接返回，合成遍继续采样旧编号 → 采到别的纹理（开屏品牌字贴图）并拉伸铺满。
  现在上下文重建后所有 GL 句柄一律作废（HDR / LDR / TAA 历史 / FSR / 深度拷贝的 fbo + tex 成对清零），
  封面只清句柄、由宿主读 `consumeCoverTexturesLost()` 重送。验证：两次「返回 → 切回前台」画面干净；
  临时关闭 `setPreserveEGLContextOnPause` 复现真实上下文丢失后仍干净（已恢复该设置）。
- 全量单测 95 项 0 失败；改动文件见 7.1。
### 2.0 V1.1.2（2026-12-06）

- **详情页播放/暂停圆环过小（已修复）**：根因在 `ui/DetailSheet.kt` 的两个 `Canvas`（进度条 + 传输区圆环）——
  `unit` 是 dp，而 `DrawScope` 内部是**像素**坐标，直接 `40f * unit` 会把整组图形缩成 1/密度
  （模拟器 density 4 → 圆环只有 Qt 的 1/4）。
- **修法**：新增 `unitPx = unit * density.density`，两个 Canvas 内的半径 / 线宽 / 刻度 / 播放头全部改用 `unitPx`；
  圆环同时改成与 Qt `ellipse` 一致的画法（line 色实心圆 + 内缩 0.6 的 paper 圆）。
- **实测**（MuMu 1440×2560）：外环 293 px = 80 单位、墨盘 213 px = 58 单位、琥珀点轨道 127.8 px ≈ 35 单位、
  刻度 26 px = 7 单位、播放头 37 px = 10 单位；与 Qt 参考图逐像素吻合（外环 574–865 vs Qt 574–866）。
- 全量单测 86 项 0 失败。改动文件：`ui/DetailSheet.kt`、`app/build.gradle.kts`、`MainActivity.kt`（版本兜底）。

### 2.0.1 V1.1.1（2026-12-06）

- 详情页与新增的全屏歌词页按 **Qt 安卓端**（`com.rmd4a.app` v1.3.33 窄屏版）重排；
  歌曲操作 / 歌词操作面板内聚在各自页面里。
- CD 盒贴纸改为动态文字（`scene3d/LabelGlyphs.kt` + `DiscGeometry.musicLabelPlane()`）。
- 暂停键圆点：暂停时停在当前位置，不再回到原点；只有换曲目才归位（`DetailOrbitState`）。
- 歌词请求加代数守卫（切歌 / 重取后旧结果丢弃）；「重新查找歌词」不再预删磁盘缓存；
  本地歌曲支持按「歌名 歌手」跨平台补词。
- 音质标签按 Qt 两套文案映射（`ui/QualityLabels.kt`）；`MusicTrack.artistId` 补齐。
- 全量单测 86 项 0 失败；MuMu 模拟器（Adreno 640）对照 Qt 参考图验证通过；真机仍未验证。

### 2.1 开屏动画跑到左上角（已修复）

- **根因**：`ui/BootOverlay.kt` 里 5 处 `withTransform { scale(...) }` 没传 pivot。
  Compose 的 `DrawTransform.scale(scaleX, scaleY, pivot = center)` 默认绕**画布中心**缩放，
  而开屏层是以左上角 (0,0) 为原点、按「舞台高度 = 1080」换算铺满全屏绘制的；手机端
  `unit`（1 舞台单位对应的像素）> 1，于是整层被甩到屏幕左上方之外。
- **修法**：5 处 `scale(...)` 全部显式传 `pivot = Offset.Zero`（外层舞台缩放、品牌三行 0.76、
  scan 的 sceneScale、ringScale、PERMISSION 字形缩放）。
- **验证**：真机抓 4 帧截图，圆圈扫描 / PERMISSION AUTHORIZED / 品牌三行 / 底部
  POWERED BY / ENTER SYSTEM 全部归位；点 ENTER SYSTEM 热区（屏幕约 870,1713）可正常跳过。

### 2.2 包名 / 版本 / 正式版签名

| 项 | 旧值 | 新值 |
|---|---|---|
| applicationId | `rhine.music.database` | `com.rmdkotlin.app` |
| 应用名（label） | Rhine Music | **RMDKOTLIN** |
| versionCode / versionName | 10331 / `1.3.31-kt` | 114 / **`V1.1.4`** |
| 签名 | `Rhine-Music-Database.key` | **`RMDKOTLIN-release.key`**（新建） |

- 新密钥在仓库根：`RMDKOTLIN-release.key` + `RMDKOTLIN-release.key.password.key`
  （PKCS12，alias `rmdkotlin-release`，RSA 4096，有效期至 2056-11-27，
  SHA-256 `29:36:B1:D9:07:9B:75:1E:15:7C:83:8B:AA:A3:76:99:7A:10:16:4B:FE:88:75:26:96:85:0B:2E:AB:E3:D7:0A`）
- ⚠️ 签名与旧正式版不同，**无法覆盖升级旧版**，需卸载后安装。
- ⚠️ `.gitignore` 只忽略 `*.key`，**口令文件 `*.password.key` 不会被忽略，不要提交**。

### 2.3 抗锯齿新增 TAA / FSR

- `protocol/MusicModels.kt`：`AaMode` 追加 `TAA("taa")`、`FSR("fsr")`（追加在末尾，不影响已有 ordinal）。
- `data/RhineSettingsStore.kt`：新增 `fsrSharpnessPercent`（默认 50，键 `fsr_sharpness_percent`）。
- `scene3d/OpticalShaders.kt`：
  - `FINAL_FRAG` 增加 `aaColor` / `useAa` / `skipAcrylic` 三个 uniform，一个着色器兼作
    「LDR 中间结果」与「呈现」；
  - 新增 `TAA_FRAG`、`EASU_FRAG`、`RCAS_FRAG`，移植自 `Qt/shaders/{taa,fsr1_easu,fsr1_rcas}.frag`。
- `scene3d/OpticalArchiveRenderer.kt`：
  - **TAA**：Halton(2,3) 8 相位抖动投影 + LDR 中间目标 + 历史双缓冲；历史按**深度 + 上一帧
    viewProj** 做相机重投影（**没有**桌面版的 velocity 几何通道——那要多画一遍全部几何），
    3×3 邻域夹紧，历史权重 0.9。深度用 `glBlitFramebuffer` 从场景 FBO 拷到深度纹理，
    不改动原 FBO 的深度附件。
  - **FSR**：LDR（渲染分辨率）→ EASU → 显示分辨率 → RCAS；锐度按 `Qt/src/fsr/FsrSharpness.h`
    的 1/√放大倍数 衰减。
  - 后处理着色器**按需创建**（`ensurePostPrograms()` + `runCatching`），失败只让 TAA / FSR
    退回「关闭」，不影响启动。
- `ui/TabScreens.kt`：抗锯齿下拉自动带出 TAA / FSR；TAA / FSR 各有一句说明文案；
  FSR 模式多一行「FSR 锐化」步进器（±10%）。
- `MainActivity.kt`：下发 `fsrSharpnessPercent`、新增 `onStepFsrSharpness` 回调、
  版本号兜底字符串改 `V1.1.2`。

---

## 3. 真机验证结论

**设备**：小米 MI 5s Plus（`lineage_natrium`），Android 15，1080×1920，density 420，
adb serial `ccb073de`。（骁龙 821 + Adreno 530，老机型。）

- 安装、冷启动 848 ms，无 FATAL，进程常驻，logcat 无着色器编译/链接报错。
- TAA / FSR 场景均正常渲染，无花屏 / 黑屏 / 错位；FSR 边缘比 TAA 更干净。

### 帧率（渲染分辨率 60% → FBO 648×1152）

| 抗锯齿模式 | FPS |
|---|---|
| 关闭 | 15 |
| FXAA | 15 |
| **TAA** | **15** |
| **FSR** | **11** |

→ TAA 在这台机器上几乎零开销；FSR 因 EASU + RCAS 跑在 1080×1920 全屏分辨率，约掉 27%。

### 与手机上另一个版本对比

手机上另装的是 **Qt 版**（包名 `rhine.music.database`，versionName 1.3.26，
启动活动 `org.qtproject.qt.android.bindings.QtActivity`，后端 **Vulkan / Adreno 530**）。

| | Qt 版 1.3.26 | Kotlin V1.1.1（渲染路径与 V1.1.2 相同） |
|---|---|---|
| 渲染后端 | Vulkan | OpenGL ES 3.0 |
| 空闲 | **2.0 FPS「按需休眠」**（帧间隔 973.8 ms，约 1 Hz 心跳，不是渲染速度） | 15 FPS（持续满帧渲染） |
| 持续滚动列表 | **18.6 FPS**（渲染 75%，画质模式关闭，Draw calls 21，常驻内存 303.3 MiB，主进程 CPU 4.0%） | 15 FPS @60%（Hero 3 / Rack 244）<br>**11 FPS @75%**（810×1440，空闲 10 FPS，Hero 6 / Rack 238） |

- **同为 810×1440 时，Kotlin 版比 Qt 版慢约 40%（11 vs 18.6 FPS）**。
- Kotlin 版用 GLSurfaceView 持续渲染，空闲也满帧跑（费电）；Qt 版空闲几乎不画。
- 非完全等价对比：后端不同（GLES 3.0 vs Vulkan）、场景实例数不同、Qt 侧「画质模式」为关闭。
- 帧率随分辨率近似线性下降（60%→75% 像素 ×1.56，FPS 15→11）→ **主要是填充率瓶颈**。

---

## 4. 待办

### 4.1 渲染性能剖析（**已完成**，工具已内置）

**做法**：`OpticalArchiveRenderer` 增加 `profilingEnabled` 开关；开启后每段绘制后调 `glFinish()`，
把每段的「CPU 提交」与「等待 GPU 完成」拆开计时，每 30 帧往 logcat 输出汇总（tag `RhineOpticalGLES3`）。
开关入口：设置 → 09 性能与诊断 → **渲染剖析**（`renderProfiling` 设置项，键 `render_profiling`）。

**实测结果**（648×1152，抗锯齿关闭，滚动列表时）：

| 段 | CPU 提交 | GPU（排序前） | GPU（排序后） |
|---|---|---|---|
| prep | 0.01 ms | ~1 ms | ~0.03 ms |
| floor | ~0.8 ms | ~5.9 ms | ~5.9 ms |
| **rack（背景 CD 架）** | ~1.1 ms | **~47.5 ms** | **~31.6 ms** |
| hero（精模 CD） | ~2.2 ms | ~3.9 ms | ~4.0 ms |
| post（色调映射 + 亚克力） | ~0.7 ms | ~8.5 ms | ~8.6 ms |
| **合计** | **~4.6 ms** | **~67 ms** | **~50 ms** |

**结论**
- **GPU 占 ~93%，CPU 只占 ~5 ms** —— 每帧 CPU 提交完全不是瓶颈，Vulkan 对此帮助有限。
- **背景 CD 架一段独占 70% 的 GPU 时间**：244 个实例 × 3 个部件（Frosted / Ivory / Diffuser），
  用的是最贵的表面着色器（3D 光场 + 法线图集），且实例按格子遍历顺序提交、没有深度排序，
  远处卡片先画、近处再整片盖掉，等于白算。
- **已落地的优化**：`drawRackInstances` 按到相机距离**从近到远排序**后提交，利用 early-z。
  rack 段 GPU 47.5 → 31.6 ms（−33%），整帧 78 → 61 ms，滚动帧率 15 → 16 FPS。
- 排序后 rack 仍占 GPU 的 63%，**下一笔大优化是给背景架做降级着色**（见 4.3）。

### 4.2 Vulkan 后端（尚未开始 · 有架构前提待决策）

⚠️ **关键前提：Kotlin 无法直接调用 Vulkan**——它是 `libvulkan.so` 的 C API，JVM 侧必须经 JNI。
可选路线：

| 路线 | 说明 | 代价 |
|---|---|---|
| A. JNI + C++/NDK | 常规做法；工程需新增 CMake + NDK 构建链 | **打破本工程「纯 Kotlin 架构重写」的定位**；工作量最大（管线/描述符/SPIR-V/纹理上传/实例化绘制/深度/混合全量移植） |
| B. JNA 映射 `libvulkan.so` | 不写 C++ | 需手工映射上百个 Vulkan 结构体，Android 上有兼容与性能风险 |
| C. 不上 Vulkan，改为优化 GLES | 剖析后针对热点优化 | 可能追不平 Vulkan 的 40% 差距，但不破坏架构 |

**建议先做完 4.1 的剖析再定**：如果瓶颈在着色器/填充率，GLES 侧优化可能就能追回大部分差距；
如果瓶颈在每帧 CPU 提交或驱动路径，Vulkan 的收益才确定。

### 4.3 其它可选优化（按剖析结论排序）

1. **背景架降级着色**（最大剩余项，rack 仍占 GPU 63%）：背景实例当前与精模共用最贵的表面着色器，
   可为背景架出一个精简变体（省掉 3D 光场采样 / 法线图集 / 透射分支），预计再砍 10~20 ms；
   需保证观感与桌面版一致。
2. **post 段精简**（8.5 ms）：`FINAL_FRAG` 的 soften 是 4~8 次采样，底部亚克力 frosted 是 5 次采样。
3. ~~**空闲按需渲染**~~（**V1.1.3 已落地**：闲置 0 FPS、后台停渲染，见 2.0）。
4. **削减每帧实例数**（背景 Rack 约 238~244 个）。

### 4.4 正式包状态

`output/RMDKOTLIN.V1.1.4-android-arm64-v8a-signed.apk` 在 V1.1.3 基础上加入快速拖动切换歌单的卡顿修复
（签名校验通过：`CN=RMDKOTLIN`，SHA-256 `2936b1d9…e3d70a`）。

---

## 5. 关键坑（踩过的，别再踩）

1. **GLSL ES 3.00 不做 int→float 隐式转换**。从桌面 GLSL 440 直接搬过来的 `(1 - pp.x)`、
   `float len = 0;` 在设备上**编译失败**。必须写 `1.0` / `0.0`。
2. **可选渲染路径不要在启动路径上硬失败**。后处理着色器曾被写成启动时无条件创建，
   `createProgram` 失败直接抛异常 → 应用启动即崩（与当前选的抗锯齿模式无关）。
   现已改为按需创建 + `runCatching` 降级。
3. **新增着色器先离线校验再装机**。用 NDK 自带
   `ndk/27.2.12479018/shader-tools/windows-x86_64/glslc.exe`；
   它固定输出 SPIR-V，所以 `#version 310`、`location`、`binding` 这几类报错是**噪声**
   （原有的 SURFACE / QUAD 着色器同样会报），要过滤后只看真实语法错误。
4. **`adb root` 会让这台手机从 USB 设备列表彻底掉线**，需要重插数据线并重新授权。
   改设置项一律用 `adb shell input tap / swipe`。
5. **Qt 版列表滑动带惯性**，一次快速 swipe 会甩到页面底部；定位要用慢速 swipe（duration ≥ 500 ms）。
6. **Git Bash 路径转换**：`/sdcard/x.png` 会被当本地路径改写，必须 `export MSYS_NO_PATHCONV=1`；
   `adb pull` 的本地路径要用 Windows 绝对路径（`E:/...`），不要用 `/tmp`。
7. **共享资源依赖**：`app/build.gradle.kts` 的 `syncRhineAssets` 要求
   `repoRoot/output/android-resources` 存在，否则构建失败。
8. **Compose `Canvas` 的 `DrawScope` 内部是像素坐标**。设计稿换算出来的 `unit` 是 dp，
   直接乘进 `drawCircle` / `drawRect` 会让图形缩成 1/密度（密度越高越小）。
   要么 `dp.toPx()`（或 `unit * density.density`），要么用 `size.width / 设计宽` 的比例；
   `Modifier.size(x.dp)` 只决定画布大小，**不会**把内部坐标变成 dp。

---

## 6. 环境与常用命令

```bash
# 环境
SDK="C:/Users/92990/Documents/kimi/tasks/2026-10-28/14-45-10-fd450ae6/tools/android-sdk"
ADB="$SDK/platform-tools/adb.exe"
export MSYS_NO_PATHCONV=1

# 构建正式版并出包
cd E:/antigravity/upstream-v1.3.25/android-kotlin
./gradlew :app:assembleRelease
cp app/build/outputs/apk/release/app-release.apk \
   "E:/antigravity/upstream-v1.3.25/output/RMDKOTLIN.V1.1.4-android-arm64-v8a-signed.apk"

# 安装 / 启动
"$ADB" install -r "E:/antigravity/upstream-v1.3.25/output/RMDKOTLIN.V1.1.4-android-arm64-v8a-signed.apk"
"$ADB" shell am start -W -n com.rmdkotlin.app/rhine.music.database.kotlin.MainActivity

# 截图
"$ADB" shell screencap -p /sdcard/x.png
"$ADB" pull /sdcard/x.png "E:/antigravity/upstream-v1.3.25/output/aa-test/x.png"

# 抓崩溃 / 着色器报错
"$ADB" logcat -d -t 400 | grep -i -E "FATAL|AndroidRuntime|Shader compile|Program link|RhineOptical"

# 着色器离线校验：从 OpticalShaders.kt 提取 const val 原始字符串（替换 $COMMON_BLOCK）后
#   glslc -fshader-stage=fragment --target-env=opengl X.frag -o /dev/null
```

**JDK**：`C:/Program Files/Java/jdk-21.0.11`（keytool / javap 在此，`javapath` 里没有 keytool）。

---

## 7. 历史批次改动文件清单（TAA / FSR / 开屏批次）

| 文件 | 改动 |
|---|---|
| `app/src/main/kotlin/.../ui/BootOverlay.kt` | 5 处 `scale` 传 `pivot = Offset.Zero` |
| `app/build.gradle.kts` | applicationId / versionCode / versionName / signingConfig（`rmdKotlinRelease`） |
| `app/src/main/AndroidManifest.xml` | `android:label="RMDKOTLIN"` |
| `.../MainActivity.kt` | 版本号兜底、FSR 锐化下发与回调 |
| `.../protocol/MusicModels.kt` | `AaMode` 增加 TAA / FSR |
| `.../data/RhineSettingsStore.kt` | `fsrSharpnessPercent` 读写；新增 `renderProfiling` |
| `.../scene3d/OpticalShaders.kt` | `FINAL_FRAG` 三 uniform；新增 `TAA_FRAG` / `EASU_FRAG` / `RCAS_FRAG` |
| `.../scene3d/OpticalArchiveRenderer.kt` | 深度拷贝、抖动、LDR / TAA 历史 / FSR 目标与各 pass、按需创建着色器；**渲染剖析埋点**；**背景实例前向排序** |
| `.../ui/TabScreens.kt` | 抗锯齿说明文案、FSR 锐化步进器、`onStepFsrSharpness`；新增「渲染剖析」行与 `onSelectRenderProfiling` |
### 7.1 V1.1.3 改动文件清单

| 文件 | 改动 |
|---|---|
| `app/build.gradle.kts` | versionCode 113 / versionName `V1.1.3` |
| `.../MainActivity.kt` | 分栏固定列模型；启动暂停 effect（`uiLiveInstances` 等）；封面代数 `coverGeneration`；版本兜底 `V1.1.3` |
| `.../scene3d/OpticalArchiveView.kt` | 整文件重写：失效回调实例字段、按身份解绑、`setPreserveEGLContextOnPause(true)` |
| `.../scene3d/OpticalSceneController.kt` | `wallDt` / `bootDt` 开屏墙钟；`needsFrame()` 等按需渲染 |
| `.../scene3d/OpticalArchiveRenderer.kt` | 上下文重建后全部 GL 句柄作废；`resetCoverTexturesForNewContext()` / `consumeCoverTexturesLost()` |
| `.../audio/RhineMediaService.kt` | `lastPlayReadyAtMs` + `pauseLegacyPlayback(uiDestroyedAtMs)` |
| `.../ui/RhineTheme.kt` | `ArchiveSlotKey.archiveLane` |
| `app/src/test/.../OpticalSceneControllerTest.kt` | 按需渲染 / 开屏时钟相关用例 |
### 7.2 本轮（V1.1.4）改动文件清单

| 文件 | 改动 |
|---|---|
| `app/build.gradle.kts` | versionCode 114 / versionName `V1.1.4` |
| `.../MainActivity.kt` | 拖动停手后加载（`scheduleScrollSettleLoad`）、选中音效节流、封面预取防抖、版本兜底 `V1.1.4` |
| `.../scene3d/OpticalArchiveRenderer.kt` | 封面位图弱引用去重、每帧上传限额（封面 / 标签各 2）、队列未清空要下一帧 |



**产物与临时文件**
- `output/RMDKOTLIN.V1.1.4-android-arm64-v8a-signed.apk` — 正式版交付物
- `output/boot-test/` — 开屏验证截图
- `output/aa-test/` — TAA / FSR / 帧率对比截图
- `output/shader-check/` — 离线校验用的 GLSL 导出件（**可删**）

**会话记忆**：`.workbuddy/memory/2026-12-05.md`

---

## 8. 手机上的当前状态

- `com.rmdkotlin.app`（RMDKOTLIN V1.0.0）：抗锯齿 = 关闭，渲染分辨率 = 60%，
  **实时性能诊断面板 = 显示**（剖析/对比时打开的，不需要可关）。
- `rhine.music.database`（Qt 版 1.3.26）：它的性能面板已关闭。
