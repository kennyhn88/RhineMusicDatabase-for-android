/*
 * @name 洛雪示例源（仅供测试）
 * @description 演示洛雪自定义源协议的最小脚本：声明 kw/musicUrl，收到解析请求时返回一段公开测试音频。不是真实音源，不能用来听歌；真实使用请导入星海等第三方自定义源脚本。
 * @author Rhine Lab
 * @homepage https://github.com/lyswhut/lx-music-desktop
 * @version 1.0.0
 */

// 洛雪自定义源协议（与 rhine-lab-music 桌面端 preload.js 一致）：
// 1. 调用 lx.send('inited', { sources }) 声明本脚本能解析的平台/动作/音质；
// 2. 调用 lx.on('request', handler) 注册解析处理；主程序播放时把
//    { source, action, info: { type, musicInfo } } 发过来，handler 返回
//    musicUrl（字符串 URL）、lyric（{ lyric, tlyric }）或 pic（字符串 URL）。
// 3. 联网用 lx.request(url, { method, headers, body/form/formData, timeout }, callback)。
//    callback(err, resp, body)，resp.body 已尝试解析为 JSON。

lx.send('inited', {
  sources: {
    kw: {
      type: 'music',
      actions: ['musicUrl'],
      qualitys: ['128k', '320k', 'flac', 'flac24bit'],
    },
  },
})

lx.on('request', ({ source, action, info }) => {
  if (source !== 'kw' || action !== 'musicUrl') {
    return Promise.reject(new Error('unsupported source/action: ' + source + '/' + action))
  }
  const musicInfo = info.musicInfo || {}
  // 测试用：不论哪首歌都返回同一段公开测试音频，仅验证“初始化 → 解析 → 播放”
  // 整条链路能跑通。真实脚本会在这里用 musicInfo.songmid / name / singer
  // 去平台接口换取真正的播放地址。
  void musicInfo
  return Promise.resolve('https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3')
})
