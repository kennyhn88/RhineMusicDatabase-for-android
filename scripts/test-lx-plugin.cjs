#!/usr/bin/env node
'use strict';

/**
 * 洛雪音乐源插件（lx）离线契约测试。
 * 不联网：只覆盖 Registry 发现、manifest 白名单、脚本头解析、
 * N_MINFO 音质映射、酷我歌词解码、vm 沙箱里的 lx API。
 * 需要真实酷我接口的用例在 scripts/smoke-lx-plugin.cjs（另跑）。
 *
 * 用法：node --test scripts/test-lx-plugin.cjs
 */

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const path = require('node:path');
const zlib = require('node:zlib');

const root = path.resolve(__dirname, '..');
const pluginDir = path.join(root, 'MusicBridge/local-plugins/lx');
const plugin = require(path.join(pluginDir, 'plugin.cjs'));
const { PluginRegistry } = require('../MusicBridge/core/registry.cjs');
const { assertValid } = require('../MusicBridge/plugins/sdk/models.cjs');
const { createHost } = require('../MusicBridge/core/host.cjs');

const EXAMPLE_SCRIPT = fs.readFileSync(path.join(pluginDir, 'user-api.example.js'), 'utf8');

function hostWithDataDir(dir) {
    return createHost(
        { cookies: {}, env: { LX_DATA_DIR: dir } },
        async () => ({ body: { code: 200 }, cookies: [] }),
    );
}

test('manifest 能被 Registry 发现，操作白名单与入口一致', () => {
    const registry = new PluginRegistry(path.join(root, 'MusicBridge/local-plugins'), {});
    assert.equal(registry.has('lx'), true);
    assert.deepEqual(registry.getProblems(), []);
    for (const operation of ['search', 'songs', 'detail', 'playback', 'lyrics', 'capabilities']) {
        assert.equal(registry.supportsOperation('lx', operation), true, operation);
    }
    assert.equal(registry.supportsOperation('lx', 'login'), false);
    const manifest = registry.list().find((entry) => entry.id === 'lx');
    assert.equal(manifest.apiVersion, '2.0');
    assert.equal(manifest.display.name, '洛雪音乐源');
    assert.equal(manifest.runtime.env.LX_DATA_DIR, '$dataDir');
});

test('脚本头注释解析与 LX 桌面端一致（字段截断、缺头注释拒绝）', () => {
    const info = plugin._test.parseScriptInfo(EXAMPLE_SCRIPT);
    assert.equal(info.name, '洛雪示例源（仅供测试）');
    assert.equal(info.version, '1.0.0');
    assert.equal(info.author, 'Rhine Lab');
    assert.throws(() => plugin._test.parseScriptInfo('lx.send("inited", {})'), /无效的自定义源文件/);
    const longName = '/*\n * @name ' + 'x'.repeat(100) + '\n * @version 9.9.9\n */\n';
    assert.equal(plugin._test.parseScriptInfo(longName).name.length, 27); // 24 + '...'
});

test('N_MINFO 音质映射与 LX kw/musicSearch.js 一致', () => {
    const types = plugin._test.kwTypesFromMinfo(
        'level:dtsx,bitrate:25000,format:mmp4,size:8.04Mb;level:ff,bitrate:2000,format:flac,size:34.55Mb;level:p,bitrate:320,format:mp3,size:11.42Mb;level:h,bitrate:128,format:mp3,size:4.57Mb',
    );
    assert.deepEqual(types.map((entry) => entry.type), ['128k', '320k', 'flac']);
    assert.deepEqual(plugin._test.kwTypesFromMinfo('level:zz,bitrate:4000,format:flac,size:1Mb'), [
        { type: 'flac24bit', size: '1Mb' },
    ]);
    assert.deepEqual(plugin._test.kwTypesFromMinfo(''), []);
});

test('酷我歌词解码：TP=content + zlib + base64 + yeelion 异或往返', async () => {
    const lrc = '[00:01.00]你好\n[00:02.00]世界\n';
    const key = Buffer.from('yeelion');
    const raw = Buffer.from(lrc, 'utf8');
    const xored = Buffer.alloc(raw.length);
    for (let i = 0; i < raw.length; i++) xored[i] = raw[i] ^ key[i % key.length];
    const payload = Buffer.concat([
        Buffer.from('TP=content\r\nlrcx=1\r\n\r\n'),
        zlib.deflateSync(Buffer.from(xored.toString('base64'), 'utf8')),
    ]);
    assert.equal(await plugin._test.decodeKwLyric(payload), lrc);
    assert.equal(await plugin._test.decodeKwLyric(Buffer.from('not a lyric')), '');
});

test('示例脚本在 vm 沙箱里初始化，声明 kw/musicUrl，解析返回测试地址', async () => {
    const info = plugin._test.parseScriptInfo(EXAMPLE_SCRIPT);
    const runtime = new plugin._test.LxScriptRuntime(info, EXAMPLE_SCRIPT);
    await runtime.init();
    assert.deepEqual(runtime.sources, {
        kw: { type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac', 'flac24bit'] },
    });
    const url = await runtime.request('kw', 'musicUrl', {
        type: '320k',
        musicInfo: { name: '发如雪', singer: '周杰伦', songmid: '118990', source: 'kw', interval: '04:59' },
    });
    assert.equal(url, 'https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3');
    await assert.rejects(runtime.request('kg', 'musicUrl', { type: '320k', musicInfo: {} }), /不支持/);
    await assert.rejects(
        runtime.request('kw', 'lyric', { musicInfo: {} }),
        /不支持/,
    );
});

test('lx.request 走 Node http，能拿到本地服务器的 JSON，crypto/zlib 工具可用', async (t) => {
    const server = http.createServer((request, response) => {
        if (request.url === '/json') {
            response.setHeader('Content-Type', 'application/json');
            response.end(JSON.stringify({ ok: true, echo: request.headers['x-test'] || '' }));
            return;
        }
        response.statusCode = 404;
        response.end();
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    t.after(() => server.close());
    const port = server.address().port;
    const script = [
        '/*',
        ' * @name 本地请求测试',
        ' * @version 1.0.0',
        ' */',
        "lx.send('inited', { sources: { kw: { type: 'music', actions: ['musicUrl'], qualitys: ['320k'] } } })",
        'lx.on("request", ({ source, action, info }) => {',
        '  return new Promise((resolve, reject) => {',
        `    lx.request('http://127.0.0.1:${port}/json', { headers: { "x-test": "hello" } }, (err, resp, body) => {`,
        '      if (err) return reject(err)',
        '      const md5 = lx.utils.crypto.md5("abc")',
        '      if (md5 !== "900150983cd24fb0d6963f7d28e17f72") return reject(new Error("md5 mismatch"))',
        '      if (body.ok !== true || body.echo !== "hello") return reject(new Error("bad body"))',
        '      resolve("https://example.com/test.mp3")',
        '    })',
        '  })',
        '})',
        '',
    ].join('\n');
    const runtime = new plugin._test.LxScriptRuntime(plugin._test.parseScriptInfo(script), script);
    await runtime.init();
    assert.equal(
        await runtime.request('kw', 'musicUrl', { type: '320k', musicInfo: {} }),
        'https://example.com/test.mp3',
    );
});

test('未初始化的脚本（不调 inited）会超时失败，不会无限挂起', async () => {
    const script = '/*\n * @name 坏脚本\n * @version 1.0.0\n */\n// 故意不调用 lx.send("inited")\n';
    const runtime = new plugin._test.LxScriptRuntime(plugin._test.parseScriptInfo(script), script);
    await assert.rejects(runtime.init(), /初始化超时/);
});

test('插件入口：无脚本时 playback 明确报未导入，capabilities 通过模型校验', async (t) => {
    const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'rhine-lx-test-'));
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    // 随包脚本（user-api.js）存在时 loadRuntime 会回退到它，“无脚本”就测不到；
    // 本用例把它临时移开，测完恢复。注意本用例必须排在任何会触发
    // loadRuntime 缓存随包脚本的用例之前（本文件里只有它与后置的导入用例用
    // plugin.create，后置用例都带自己的导入脚本，不会缓存随包脚本）。
    const bundled = path.join(pluginDir, 'user-api.js');
    const backup = bundled + '.test-bak';
    const hadBundled = fs.existsSync(bundled);
    if (hadBundled) fs.renameSync(bundled, backup);
    t.after(() => {
        if (hadBundled && fs.existsSync(backup)) fs.renameSync(backup, bundled);
    });
    const api = plugin.create(hostWithDataDir(tmp));
    const capabilities = await api.dispatchNative('capabilities', []);
    assertValid('capabilities', capabilities);
    assert.equal(capabilities.search, true);
    assert.equal(capabilities.login, false);
    await assert.rejects(
        api.dispatchNative('playback', [{ id: 'kw_118990', title: '发如雪', artist: '周杰伦', extensions: { lxSource: 'kw', songmid: '118990' } }, '320k', false]),
        /未导入洛雪自定义源脚本/,
    );
    const status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.inited, false);
    assert.deepEqual(status.scripts, []);
});

test('脚本 host 提取与白名单判定，与 Qt allowsMediaEndpoint 规则一致', () => {
    const xinghai = fs.readFileSync(path.join(pluginDir, 'user-api.js'), 'utf8');
    const hosts = plugin._test.extractScriptHosts(xinghai);
    // 星海三域名回退（裸域名常量拼 URL）+ ChKSz/GD 的 API 域名。
    for (const expected of ['yy1.zddyr.top', 'zrcdy.dpdns.org', 'yy.zddyr.top', 'zddyr.top',
        'gc.kxwa.top', 'api.chksz.com', 'music-api.gdstudio.xyz']) {
        assert.ok(hosts.includes(expected), expected + ' 缺失，实际：' + hosts.join(','));
    }
    assert.equal(plugin._test.hostAllowed('https://yy1.zddyr.top/lx/api/kwplay.php?mid=1'), true);
    assert.equal(plugin._test.hostAllowed('https://zrcdy.dpdns.org/lx/x.js'), true);
    assert.equal(plugin._test.hostAllowed('https://sub.kuwo.cn/x.mp3'), true);
    assert.equal(plugin._test.hostAllowed('http://kuwo.cn/x.mp3'), true);
    assert.equal(plugin._test.hostAllowed('https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3'), false);
    assert.equal(plugin._test.hostAllowed('https://example.com/test.mp3'), false);
    assert.equal(plugin._test.hostAllowed('not a url'), false);
});

test('/lx/import：重复内容直接切到已有源（不报错），20 个上限，导入后自动激活并返回 hosts', async (t) => {
    const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'rhine-lx-test-'));
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const api = plugin.create(hostWithDataDir(tmp));
    const first = await api.dispatchRoute('/lx/import', { script: EXAMPLE_SCRIPT });
    assert.equal(first.inited, true);
    assert.equal(first.imported.name, '洛雪示例源（仅供测试）');
    // 示例脚本头注释里的 @homepage 与解析地址都在 hosts 里。
    assert.deepEqual(first.hosts, ['github.com', 'www.soundhelix.com']);
    // 同一脚本再导一次：不报错，直接切到已有源并标 alreadyImported，不多出条目。
    const again = await api.dispatchRoute('/lx/import', { script: EXAMPLE_SCRIPT });
    assert.equal(again.alreadyImported, true);
    assert.equal(again.imported.id, first.imported.id);
    assert.equal(again.imported.name, '洛雪示例源（仅供测试）');
    const afterDup = await api.dispatchRoute('/lx/status', {});
    assert.equal(afterDup.scripts.length, 1);
    assert.equal(afterDup.activeId, first.imported.id);
    // 20 个上限：再导 19 个名字不同的脚本（共 20 个），第 21 个拒绝。
    for (let i = 0; i < 19; i++) {
        const variant = EXAMPLE_SCRIPT.replace('洛雪示例源（仅供测试）', `测试源 ${i}`);
        await api.dispatchRoute('/lx/import', { script: variant });
    }
    const status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.scripts.length, 20);
    assert.equal(status.maxScripts, 20);
    await assert.rejects(
        api.dispatchRoute('/lx/import', { script: EXAMPLE_SCRIPT.replace('洛雪示例源（仅供测试）', '第二十一个') }),
        /最多导入 20 个/,
    );
});

test('/lx/importUrl：跟随重定向、解 gzip；非 http(s) 与 404 拒绝', async (t) => {
    const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'rhine-lx-test-'));
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const gzipped = zlib.gzipSync(Buffer.from(EXAMPLE_SCRIPT, 'utf8'));
    const server = http.createServer((request, response) => {
        if (request.url === '/redir') {
            response.writeHead(302, { Location: '/script.js' });
            response.end();
            return;
        }
        if (request.url === '/script.js') {
            response.setHeader('Content-Type', 'application/javascript');
            response.setHeader('Content-Encoding', 'gzip');
            response.end(gzipped);
            return;
        }
        response.statusCode = 404;
        response.end('nope');
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    t.after(() => server.close());
    const port = server.address().port;
    const api = plugin.create(hostWithDataDir(tmp));
    const imported = await api.dispatchRoute('/lx/importUrl', { url: `http://127.0.0.1:${port}/redir` });
    assert.equal(imported.imported.name, '洛雪示例源（仅供测试）');
    assert.equal(imported.inited, true);
    // 同一地址再导一次：内容重复，直接切到已有源并标 alreadyImported，不报错。
    const again = await api.dispatchRoute('/lx/importUrl', { url: `http://127.0.0.1:${port}/script.js` });
    assert.equal(again.alreadyImported, true);
    assert.equal(again.imported.id, imported.imported.id);
    await assert.rejects(api.dispatchRoute('/lx/importUrl', { url: 'ftp://example.com/x.js' }), /http\(s\)/);
    await assert.rejects(
        api.dispatchRoute('/lx/importUrl', { url: `http://127.0.0.1:${port}/missing.js` }),
        /HTTP 404/,
    );
});

test('/lx/activate、/lx/remove 与 /lx/status：切换、删除、lastResolve 记录', async (t) => {
    const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'rhine-lx-test-'));
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const api = plugin.create(hostWithDataDir(tmp));
    const a = await api.dispatchRoute('/lx/import', { script: EXAMPLE_SCRIPT });
    const bScript = EXAMPLE_SCRIPT.replace('洛雪示例源（仅供测试）', '第二个源');
    const b = await api.dispatchRoute('/lx/import', { script: bScript });
    // 刚导入的 B 是当前源；切回 A。
    let status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.activeId, b.imported.id);
    const activated = await api.dispatchRoute('/lx/activate', { id: a.imported.id });
    assert.equal(activated.activeId, a.imported.id);
    assert.deepEqual(activated.hosts, ['github.com', 'www.soundhelix.com']);
    // 示例脚本解析返回固定测试地址：playback 成功，lastResolve 记录 host 与白名单判定。
    const playback = await api.dispatchNative('playback', [
        { id: 'kw_118990', title: '发如雪', artist: '周杰伦', extensions: { lxSource: 'kw', songmid: '118990' } },
        '320k',
        false,
    ]);
    assert.equal(playback.url, 'https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3');
    status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.lastResolve.ok, true);
    assert.equal(status.lastResolve.title, '发如雪');
    assert.equal(status.lastResolve.quality, '320k');
    assert.equal(status.lastResolve.host, 'www.soundhelix.com');
    assert.equal(status.lastResolve.hostAllowed, false);
    assert.equal(status.lastResolve.url, undefined);
    assert.ok(status.playbackHosts.includes('zddyr.top'));
    assert.deepEqual(status.hosts, ['github.com', 'www.soundhelix.com']);
    // 删除当前源 A：activeId 清空，回退到剩余脚本 B；再删 B，列表为空。
    await api.dispatchRoute('/lx/remove', { id: a.imported.id });
    status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.activeId, null);
    assert.equal(status.scripts.length, 1);
    assert.equal(status.scripts[0].id, b.imported.id);
    await api.dispatchRoute('/lx/remove', { id: b.imported.id });
    status = await api.dispatchRoute('/lx/status', {});
    assert.deepEqual(status.scripts, []);
    assert.equal(status.bundled, true);
});

test('音质回退：脚本只声明到 flac 时，要 flac24bit 降到 flac 播，不直接失败', async (t) => {
    const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'rhine-lx-test-'));
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const api = plugin.create(hostWithDataDir(tmp));
    // 像星海一样只声明到 flac 的脚本。
    const flacOnly = EXAMPLE_SCRIPT.replace(
        "qualitys: ['128k', '320k', 'flac', 'flac24bit']",
        "qualitys: ['128k', '320k', 'flac']",
    );
    assert.notEqual(flacOnly, EXAMPLE_SCRIPT);
    const imported = await api.dispatchRoute('/lx/import', { script: flacOnly });
    assert.equal(imported.imported.name, '洛雪示例源（仅供测试）');
    // 应用要 flac24bit：应降到 flac 解析成功，而不是报“不支持”。
    const playback = await api.dispatchNative('playback', [
        { id: 'kw_118990', title: '发如雪', artist: '周杰伦', extensions: { lxSource: 'kw', songmid: '118990' } },
        'flac24bit',
        false,
    ]);
    assert.equal(playback.url, 'https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3');
    assert.equal(playback.qualityId, 'flac');
    assert.equal(playback.tier, 'lossless');
    const status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.lastResolve.ok, true);
    assert.equal(status.lastResolve.quality, 'flac');
    assert.equal(status.lastResolve.requestedQuality, 'flac24bit');
    // 128k 仍直接命中，不回退。
    const low = await api.dispatchNative('playback', [
        { id: 'kw_118990', title: '发如雪', artist: '周杰伦', extensions: { lxSource: 'kw', songmid: '118990' } },
        '128k',
        false,
    ]);
    assert.equal(low.qualityId, '128k');
});

test('跨平台匹配打分：标题/歌手/专辑/时长，宁可不匹配也不播错歌', () => {
    const { normalizeForMatch, matchScore, matchAccepted } = plugin._test;
    assert.equal(normalizeForMatch('听海（萨克斯版）'), normalizeForMatch('听海'));
    assert.equal(normalizeForMatch('  Fa Ruxue '), 'faruxue');
    const want = { title: '听海', artist: '张惠妹', album: 'Bad Boy', durationMs: 240000 };
    const exact = { title: '听海', artist: '张惠妹', album: 'Bad Boy', durationMs: 241000 };
    const exactScore = matchScore(want, exact);
    assert.deepEqual(
        [exactScore.titleScore, exactScore.artistScore, exactScore.albumScore, exactScore.durationScore],
        [3, 2, 1, 1],
    );
    assert.equal(matchAccepted(want, exactScore), true);
    // 标题对、歌手不对：不接受，回退平台自身。
    const wrongArtist = matchScore(want, { title: '听海', artist: '李宗盛', album: '', durationMs: 0 });
    assert.equal(matchAccepted(want, wrongArtist), false);
    // 标题不对：不接受。
    const wrongTitle = matchScore(want, { title: '听雨', artist: '张惠妹', album: '', durationMs: 0 });
    assert.equal(matchAccepted(want, wrongTitle), false);
    // 多歌手用顿号：任一相符即可。
    const feat = matchScore(
        { title: '夜曲', artist: '周杰伦、费玉清', album: '', durationMs: 0 },
        { title: '夜曲', artist: '周杰伦', album: '', durationMs: 0 },
    );
    assert.equal(feat.artistScore, 2);
    assert.equal(matchAccepted({ title: '夜曲', artist: '周杰伦、费玉清', album: '', durationMs: 0 }, feat), true);
    // 无歌手信息时只认标题全等。
    const noArtist = { title: '听海', artist: '', album: '', durationMs: 0 };
    assert.equal(matchAccepted(noArtist, matchScore(noArtist, { title: '听海', artist: '张惠妹', album: '', durationMs: 0 })), true);
    assert.equal(matchAccepted(noArtist, matchScore(noArtist, { title: '听海啊', artist: '张惠妹', album: '', durationMs: 0 })), false);
});

test('/lx/resolve-track：直接 songmid 解析、应用档位映射、解析来源标记', async (t) => {
    const tmp = fs.mkdtempSync(path.join(require('node:os').tmpdir(), 'rhine-lx-test-'));
    t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
    const api = plugin.create(hostWithDataDir(tmp));
    await api.dispatchRoute('/lx/import', { script: EXAMPLE_SCRIPT });
    const track = { id: 'kw_118990', title: '发如雪', artist: '周杰伦', extensions: { lxSource: 'kw', songmid: '118990' } };
    const direct = await api.dispatchRoute('/lx/resolve-track', {
        title: track.title, artist: track.artist, songmid: '118990', type: 'flac24bit',
    });
    assert.equal(direct.url, 'https://www.soundhelix.com/examples/mp3/SoundHelix-Song-1.mp3');
    assert.equal(direct.qualityId, 'flac24bit');
    assert.equal(direct.tier, 'hires');
    assert.equal(direct.resolver, 'lx');
    assert.equal(direct.matched, null);
    // 应用侧档位（塞壬 lossless / 原始）映射到 LX 音质。
    const lossless = await api.dispatchRoute('/lx/resolve-track', {
        title: track.title, artist: track.artist, songmid: '118990', type: 'lossless',
    });
    assert.equal(lossless.qualityId, 'flac');
    const original = await api.dispatchRoute('/lx/resolve-track', {
        title: track.title, artist: track.artist, songmid: '118990', type: 'original',
    });
    assert.equal(original.qualityId, 'flac24bit');
    // lastResolve 记录解析来源与实际音质。
    const status = await api.dispatchRoute('/lx/status', {});
    assert.equal(status.lastResolve.ok, true);
    assert.equal(status.lastResolve.resolver, 'lx');
    assert.equal(status.lastResolve.matchedDirect, true);
    // 只声明到 flac 的脚本：要 flac24bit 降到 flac。
    const flacOnly = EXAMPLE_SCRIPT.replace(
        "qualitys: ['128k', '320k', 'flac', 'flac24bit']",
        "qualitys: ['128k', '320k', 'flac']",
    );
    await api.dispatchRoute('/lx/import', { script: flacOnly });
    const fallback = await api.dispatchRoute('/lx/resolve-track', {
        title: track.title, artist: track.artist, songmid: '118990', type: 'flac24bit',
    });
    assert.equal(fallback.qualityId, 'flac');
    const status2 = await api.dispatchRoute('/lx/status', {});
    assert.equal(status2.lastResolve.quality, 'flac');
    assert.equal(status2.lastResolve.requestedQuality, 'flac24bit');
});
