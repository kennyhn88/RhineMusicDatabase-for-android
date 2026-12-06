# 洛雪音乐源插件（lx）

把洛雪音乐（LX Music）的“自定义源”机制搬进 RMD4A：导入一份洛雪自定义源
脚本（例如星海音乐源 v3.2.22），就能用它解析音乐播放地址。

**模型（对照桌面版）**：平台只负责搜歌，洛雪源是所有平台默认优先的
播放解析器。播任何平台的歌，都先走当前自定义源脚本解析地址；解析不到
或脚本不支持时，再回退该平台自己的解析。不用切换到“洛雪音乐源”平台。
桌面版就是这样：平台（kw/kg/tx/wy/mg）与接口源（apiSource）分开，
各平台 `getMusicUrl` 只有一行，调当前接口源；音质也跟着接口源走。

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
   - **已装好的应用**：设置 → 基本设置 → 自定义源 → 管理自定义源：
     “导入本地文件”（系统文件选择器，只选 `.js`，可多选）或“在线导入”
     （输入 http(s) 地址下载后导入）。也可以直接把 `.js` 放进应用数据
     目录 `plugin-data/lx/`，插件启动时自动扫描。导入后自动切换为当前源。
2. 不用切平台：在任何平台（塞壬唱片等）搜歌、播放，都会先走当前自定义源
   脚本解析地址。别的平台的歌没有酷我 songmid 时，插件按歌名+歌手在酷我
   里找最匹配的一首再解析（标题、歌手都必须沾边，否则宁可失败回退平台
   自身，也不播错歌）；lx 自己搜出的歌自带 songmid，直接解析。
   播放失败时看提示：
   - “未导入洛雪自定义源脚本” → 还没放脚本，直接走平台自身解析；
   - “酷我未找到匹配歌曲” → 酷我里没有这首歌的匹配版本，回退平台自身；
   - “自定义源不支持 kw 的 musicUrl（flac）” → 脚本声明的音质里没有
     flac，现在会自动往下降档（flac24bit→flac→320k→128k），一般不会再
     看到这个错。
   - 播放页底部有“临时诊断（播放排障）”面板：显示当前源、初始化状态、
     最近一次解析（歌曲/音质/解析出的 host/成功或错误）、该 host 是否在
     播放白名单内、解析来源（洛雪还是平台回退）、跨平台匹配到的歌名、
     播放器当前报错——播不了时先看它。

## 脚本管理（插件路由，前缀 /lx）

设置页（设置 → 基本设置 → 自定义源）就是这些路由的界面；也可以直接
用 `MusicApi.request('/lx/...', params)` 调用：

| 路由 | 作用 |
| --- | --- |
| `/lx/status` | 当前脚本、初始化状态、声明的 sources/qualitys、每个脚本扫出的 hosts、当前源 hosts、播放白名单（`playbackHosts`）、最近一次解析记录（`lastResolve`，只留 host 不留完整 URL）、数据目录、上限 |
| `/lx/import` | `{ script: "脚本全文" }` → 保存并设为当前源，返回初始化结果 + 该脚本的 hosts |
| `/lx/importUrl` | `{ url: "https://…/xxx.js" }` → 只接受 http(s)，跟随 5 次重定向、解 gzip/deflate/br，9,000,000 字节上限，HTTP 200 才收，然后走 `/lx/import` 的同一条校验/保存路径 |
| `/lx/activate` | `{ id }` → 切换当前源，返回该脚本的 hosts |
| `/lx/remove` | `{ id }` → 删除已导入的脚本，返回剩余当前源的 hosts |
| `/lx/resolve` | `{ source, action, musicInfo, type }` → 直接验证一次脚本解析，并记录到 `lastResolve` |
| `/lx/resolve-track` | `{ title, artist, album, duration, songmid, type }` → 默认解析入口：有 songmid 直接解析，否则按歌名+歌手在酷我里匹配后再解析；返回 `{ url, tier, qualityId, providerTier, format, bitrate, matched, resolver: 'lx' }`，并记录到 `lastResolve`（含 `resolver` / `matchedTitle` / `matchedArtist` / `matchedSongmid` / `matchedDirect` / `requestedQuality`）。无脚本报 404（调用方回退平台自身），无匹配报 404 |

导入规则（与 LX 桌面端 `importApi` 对齐）：脚本头注释必须有
`@name/@description/@author/@homepage/@version`，否则按“无效的自定义源文件”
拒绝；脚本内容按 sha256 去重，重复内容不报错、直接切到已有的源并返回
`alreadyImported: true`；最多 20 个，超了报 400。
脚本在 Node `vm` 沙箱里跑，只有 `lx.*` API，没有 DOM、没有文件系统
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
  `inited` 里声明的 qualitys；要的档位脚本不支持时自动往下降档
  （flac24bit→flac→320k→128k），返回实际用的档位，`lastResolve` 里
  同时记 `requestedQuality`（要的）和 `quality`（实际用的）。别的平台
  的档位 id（塞壬的 lossless/original 等）也会先映射到 LX 音质再解析。
  音质跟着源走是桌面版的做法：桌面版切到脚本时按脚本声明重建
  qualityList，这里插件内回退是同一效果的兜底。
- 播放地址域名白名单（`AudioPlayer::allowsMediaEndpoint` 校验，精确匹配
  或 `*.domain` 后缀匹配，不支持 `*` 通配）有两层：
  1. **运行期动态合并（主路）**：导入/切换/删除脚本时，Qt 侧从脚本里扫出
     它用到的 URL host（完整 URL + 裸域名常量，如星海的 `yy1.zddyr.top`），
     通过 `ProviderRegistry::addRuntimePlaybackHosts("lx", hosts)` 合并进
     lx 的 `mediaPolicy`；打开设置/自定义源管理/播放页、切到 lx 时也会
     按 `/lx/status` 返回的 hosts 重新合并。不同源域名不同，静态名单
     兜不住，所以这层是正解。
  2. **manifest 保底**：`manifest.json` 的 `media.hosts` 里仍有星海三域名
     回退（`zddyr.top` / `*.zddyr.top` / `dpdns.org` / `*.dpdns.org`），
     随包脚本装完就能播，不依赖运行期合并。
  3. **跨平台解析时的合并**：洛雪给别的平台解析出地址后，播放器按当前
     平台的白名单校验该地址，所以 `MusicPlayer::resolveViaLx` 会把解析出
     的 host 再合并进当前平台的运行期白名单（同一 `addRuntimePlaybackHosts`
     机制），否则 `mediaLoad` 会拒掉。
- 注意：插件自己的 `hostAllowed` 只看 manifest，不知道运行期合并的
  hosts。诊断面板“在白名单内”这一项是 Qt 侧拿合并后的
  `mediaPolicy("lx")` 算的，才是生效的判定；`/lx/status` 的
  `playbackHosts` 也是按 manifest + 当前源 hosts 给出的合并结果。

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
- 没有桌面端那样的“更新提醒”勾选：导入时 `allowShowUpdateAlert` 概念
  未移植；脚本更新靠重新导入新版本（内容不同即新增一条，不覆盖旧的，
  旧的需手动删除；内容完全相同直接切到已有的源）。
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
