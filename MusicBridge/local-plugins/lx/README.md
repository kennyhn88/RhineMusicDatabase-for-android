# 洛雪音乐源插件（lx）

把洛雪音乐（LX Music）的“自定义源”机制搬进 RMD4A：导入一份洛雪自定义源
脚本（例如星海音乐源 v3.2.22），就能用它解析音乐播放地址。

## 它是什么、不是什么

- **是**：LX 自定义源脚本运行器 + 酷我检索/歌词/封面。
  - 检索：在“洛雪音乐源”里搜歌，走酷我公开检索接口（移植自
    rhine-lab-music `src/renderer/utils/musicSdk/kw/musicSearch.js`，
    无需 token/签名）。
  - 解析播放地址：播放时把曲目信息交给已导入的自定义源脚本，脚本按
    LX 协议（`lx.send('inited')` / `lx.on('request')` / `lx.request`，
    对照 rhine-lab-music `src/main/modules/userApi/renderer/preload.js`）
    自己去平台接口换取真实播放地址，再交给播放器。
  - 歌词：先问脚本（支持 lyric 时），没有则回退酷我歌词接口；封面走
    酷我封面接口。
- **不是**：不自带任何第三方脚本，不内置星海；不破解、不绕过平台鉴权。
  酷我官方 `playUrl` 接口没有合法 token 会直接报 illegal，所以播放
  必须靠脚本自己的解析逻辑——这正是洛雪自定义源存在的原因。

## 怎么用（Kenny）

1. 拿到一份洛雪自定义源 `.js`（例如星海音乐源），有两种放法：
   - **打包前**：把文件拷到本目录，改名 `user-api.js`，再按下面“打包进 APK”
     重新构建；它是随包内置的默认脚本。**当前随包的就是星海音乐源
     v3.2.22**（2026-11-27 更新，来源
     https://zrcdy.dpdns.org/lx/xinghai-music-sourcev3.2.22.js），
     装完不用再导入，直接就能用；原名文件也一并放在本目录备查。
   - **已装好的应用**：把脚本交给插件的 `/lx/import` 路由（见“脚本管理”），
     脚本会存到应用数据目录 `plugin-data/lx/`，重启后仍在；也可以直接把
     `.js` 放进该目录，插件启动时自动扫描。
2. 在应用里切到“洛雪音乐源”提供方，搜歌、播放。播放失败时看提示：
   - “未导入洛雪自定义源脚本” → 还没放脚本；
   - “自定义源不支持 kw 的 musicUrl（flac）” → 脚本声明的音质里没有
     flac，换 320k/128k 再试，或换一份支持该音质的脚本。

## 脚本管理（插件路由，前缀 /lx）

Qt 侧目前还没有导入脚本的设置页，这些路由是给后续设置页和调试用的，
用 `MusicApi.request('/lx/...', params)` 调用：

| 路由 | 作用 |
| --- | --- |
| `/lx/status` | 当前脚本、初始化状态、声明的 sources/qualitys、数据目录 |
| `/lx/import` | `{ script: "脚本全文" }` → 保存并设为当前源，返回初始化结果 |
| `/lx/activate` | `{ id }` → 切换当前源 |
| `/lx/remove` | `{ id }` → 删除已导入的脚本 |
| `/lx/resolve` | `{ source, action, musicInfo, type }` → 直接验证一次脚本解析 |

脚本文件格式要求与 LX 桌面端一致：头注释必须有
`@name/@description/@author/@homepage/@version`，否则按“无效的自定义源文件”
拒绝。脚本在 Node `vm` 沙箱里跑，只有 `lx.*` API，没有 DOM、没有文件系统
访问，网络走 `lx.request`（15–60 秒超时，跟随重定向、解 gzip）。

## 打包进 APK

Android 构建默认只带 netease（`scripts/build-android.cjs` 里写死的
`--plugins=netease`）。本插件已做兼容处理：该脚本现在是
“netease + 有 lx 文件夹时再加 lx”，干净检出（没有 local-plugins/lx）
时行为不变。构建前确认本目录存在，跑 `npm run build:android` 即可；
桌面 `--plugins=full` 会自动带上全部 local-plugins，也包括 lx。

Qt 侧不需要改代码：描述文件（descriptor）由构建期
`scripts/export-descriptors.cjs` 从本目录的 `manifest.json` 自动导出，
提供方列表、搜索、音质选项、封面/播放域名白名单都从这里来。

## 音质与域名白名单

- 音质：`128k / 320k / flac / flac24bit`，对应 tier
  `standard / hq / lossless / hires`。实际能播哪个档，取决于脚本在
  `inited` 里声明的 qualitys；声明外的档位会明确报错，不会静默降档。
- 播放地址域名必须在 `manifest.json` 的 `media.hosts` 里（Qt
  `AudioPlayer::allowsMediaEndpoint` 会校验），目前已列酷我/酷狗/QQ/
  网易/咪咕/虾米及常见 CDN。脚本若返回了名单外的域名，播放会被 Qt
  拒绝——这时把域名补进 manifest 的 hosts/coverHosts 再重新打包。

## 检索与详情的稳定性说明（实测）

- 检索走 `search.kuwo.cn`，稳定；歌词走 `mlyric.kuwo.cn` + 移动端
  `songinfoandlrc`，稳定。
- 曲目详情（`songs`）的取数分三层，原因写在代码里：
  1. 先查检索结果缓存——正常流程一定先搜后取，缓存里有完整实体；
  2. 缓存未命中时调移动端 `songinfoandlrc`（`www.kuwo.cn` 的详情接口
     需要 kw_token，无 token 直接报 illegal，且首页现在不稳定返回
     token，所以不用它）。该接口实测不稳定：有时歌名/专辑为空、有时
     data 为 null，空响应会重试 2 次；
  3. 歌名仍为空时，用歌词首行兜底（首行一般是“歌名 - 歌手”）。
  极端情况下专辑名可能为空（上游返回缺失），不影响播放。
- 歌词里的酷我逐字时间标签 `<2646,-2646>` 会先去掉再解析，不会显示
  在行文本里。

## 未做（v1 的边界）

- 只检索酷我（kw）。脚本若声明 kg/tx/wy/mg，解析入口已按 source 通用
  实现（只要曲目带该平台 songmid 就能解析），但本插件不检索这些平台：
  它们的检索接口需要签名/token，移植量大且易随上游改动失效。
  想加时按 `kwSearch` 的样子在 `plugin.cjs` 里补一个平台的检索函数，
  再把 `search` 按 kind 分流即可，脚本侧不用改。
- 没有 Qt 设置页：导入/切换/删除脚本目前只能走 `/lx/*` 路由或放文件。
  设置页（参考 rhine-lab-music 的设置 → 基本设置 → 自定义源 →
  自定义源管理）是下一步要补的 UI 工作，不属于本次插件改动。
- 歌单/收藏/登录/评论等网易式能力没有：lx 只声明
  `search / songs / detail / playback / lyrics / capabilities`。

## 本地验证

不需要 Qt/Android 环境，Node 18+ 即可（仓库根目录执行）：

```bash
# 1. 契约：manifest 能被 Registry 发现、入口能加载、操作在白名单内
node --test scripts/test-lx-plugin.cjs

# 2. 真实接口 smoke：酷我检索 + 歌词 + 示例脚本导入/初始化/解析
#    （需要能访问 search.kuwo.cn / mlyric.kuwo.cn）
node scripts/smoke-lx-plugin.cjs
```

两个脚本都在仓库根目录的 `scripts/` 下（测试用，不进 APK）。
`user-api.example.js` 是最小协议示例脚本，只返回一段公开测试音频，
用来验证“初始化 → 解析 → 播放”链路，不是真实音源。
