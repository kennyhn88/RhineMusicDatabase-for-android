#!/usr/bin/env node
'use strict';

/**
 * 洛雪音乐源插件（lx）真实接口 smoke。
 * 需要联网（search.kuwo.cn、mlyric.kuwo.cn、www.kuwo.cn）。
 * 覆盖：酷我检索 → 详情/歌曲 → 歌词 → 示例脚本导入/初始化/解析播放 →
 * /lx/resolve-track（直接解析、跨平台匹配、无匹配拒绝）→
 * worker IPC（/plugin/lx/search 与 /lx/status 路由）。
 * 每一步都用 MusicBridge/plugins/sdk/models.cjs 做模型校验，失败即非零退出。
 *
 * 用法：node scripts/smoke-lx-plugin.cjs
 */

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const readline = require('node:readline');

const root = path.resolve(__dirname, '..');
const pluginDir = path.join(root, 'MusicBridge/local-plugins/lx');
const plugin = require(path.join(pluginDir, 'plugin.cjs'));
const { PluginRegistry } = require('../MusicBridge/core/registry.cjs');
const { assertValid } = require('../MusicBridge/plugins/sdk/models.cjs');
const { createHost } = require('../MusicBridge/core/host.cjs');

function check(condition, message) {
    if (!condition) throw new Error('SMOKE FAIL: ' + message);
    console.log('ok - ' + message);
}

async function main() {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'rhine-lx-smoke-'));
    const host = createHost(
        { cookies: {}, env: { LX_DATA_DIR: tmp } },
        async () => ({ body: { code: 200 }, cookies: [] }),
    );
    const registry = new PluginRegistry(path.join(root, 'MusicBridge/local-plugins'), {});
    check(registry.has('lx'), 'Registry 发现 lx 插件');
    const api = await registry.load('lx', host);
    check(!!api, '插件加载成功');

    // 1. 酷我检索（真实接口）
    const page = await api.dispatchNative('search', ['周杰伦', 'song', 0]);
    assertValid('search', page);
    check(page.items.length > 0, `酷我检索“周杰伦”返回 ${page.items.length} 条，total=${page.total}`);
    const first = page.items[0];
    console.log('   首条：' + first.title + ' - ' + first.artist + ' (' + first.id + '，' + first.duration + 'ms)');
    check(first.provider === 'lx' && first.kind === 'song', '检索结果是 lx:song 实体');

    // 2. songs / detail
    const tracks = await api.dispatchNative('songs', [[first.id]]);
    assertValid('songs', tracks);
    check(tracks.length === 1 && tracks[0].title === first.title, 'songs 取回同一曲目：' + tracks[0].title);
    const detail = await api.dispatchNative('detail', [first]);
    assertValid('detail', detail);
    check(detail[0].id === first.id, 'detail 返回同一实体');

    // 3. 歌词（真实酷我歌词接口；若该曲无歌词则跳过不断言失败）
    const lyrics = await api.dispatchNative('lyrics', [first]);
    if (lyrics) {
        assertValid('lyrics', lyrics);
        check(lyrics.lines.length > 0, `歌词取回 ${lyrics.lines.length} 行（timing=${lyrics.timing}）`);
        console.log('   首行：[' + lyrics.lines[0].startMs + 'ms] ' + lyrics.lines[0].text);
    } else {
        console.log('ok - 该曲无歌词（返回 null，符合契约）');
    }

    // 4. 随包脚本（星海）直接解析播放：未导入任何脚本时 loadRuntime 回退到
    //    user-api.js，playback 应返回真实播放地址（此前“无脚本报未导入”的
    //    断言已过时，随包脚本存在即有脚本；无脚本路径由离线测试覆盖）。
    const bundledPlayback = await api.dispatchNative('playback', [first, '320k', false]);
    assertValid('playback', bundledPlayback);
    check(
        /^https?:\/\//.test(bundledPlayback.url),
        '随包星海解析出播放地址：' + bundledPlayback.url,
    );
    console.log('   解析 host：' + new URL(bundledPlayback.url).hostname);

    // 4b. /lx/resolve-track（洛雪做默认解析器）：直接 songmid 与跨平台匹配。
    const direct = await api.dispatchRoute('/lx/resolve-track', {
        title: first.title, artist: first.artist, songmid: first.extensions.songmid, type: 'flac24bit',
    });
    check(/^https?:\/\//.test(direct.url), 'resolve-track 直接解析出播放地址：' + direct.url);
    check(direct.resolver === 'lx', 'resolve-track 标记解析来源 lx');
    check(direct.qualityId === 'flac', '星海只到 flac：要 flac24bit 回退到 flac（qualityId=' + direct.qualityId + '）');
    check(direct.matched === null, '直接解析不走跨平台匹配');
    const matched = await api.dispatchRoute('/lx/resolve-track', {
        title: '发如雪', artist: '周杰伦', type: '320k',
    });
    check(/^https?:\/\//.test(matched.url), 'resolve-track 跨平台匹配后解析出播放地址');
    check(matched.matched && matched.matched.title === '发如雪', '跨平台匹配到：' + (matched.matched && matched.matched.title + ' - ' + matched.matched.artist));
    check(matched.matched && matched.matched.songmid, '匹配结果带 kw songmid');
    let noMatchError = null;
    try {
        await api.dispatchRoute('/lx/resolve-track', { title: '不存在的歌名xyz123', artist: '不存在的歌手xyz123', type: '320k' });
    } catch (error) {
        noMatchError = error;
    }
    check(noMatchError && /未找到匹配/.test(noMatchError.message), 'resolve-track 无匹配时报 404，不播错歌');

    // 5. 导入示例脚本 → 初始化 → 解析播放
    const example = fs.readFileSync(path.join(pluginDir, 'user-api.example.js'), 'utf8');
    const imported = await api.dispatchRoute('/lx/import', { script: example });
    check(imported.inited === true, '示例脚本导入并初始化成功：' + imported.imported.name);
    check(imported.sources.kw.actions.includes('musicUrl'), '脚本声明 kw/musicUrl');
    const status = await api.dispatchRoute('/status', {});
    check(status.inited === true && status.sources.kw.qualitys.includes('320k'), 'status 显示已初始化，kw 支持 320k');
    const playback = await api.dispatchNative('playback', [first, '320k', false]);
    assertValid('playback', playback);
    check(/^https?:/.test(playback.url), '脚本解析出播放地址：' + playback.url);
    check(playback.tier === 'hq', '320k 对应 tier=hq');
    const playbackFlac = await api.dispatchNative('playback', [first, 'flac', false]);
    check(playbackFlac.tier === 'lossless', 'flac 对应 tier=lossless');

    // 6. 歌词在有脚本时仍可用（脚本无 lyric，回退酷我接口）
    const lyrics2 = await api.dispatchNative('lyrics', [first]);
    check(!lyrics2 || lyrics2.lines.length > 0, '有脚本时歌词仍可用（脚本无 lyric 则回退酷我）');

    // 7. worker IPC：/plugin/lx/search 与 /lx/status 路由
    await new Promise((resolve, reject) => {
        const worker = spawn(process.execPath, [path.join(root, 'MusicBridge/worker.cjs')], {
            stdio: ['pipe', 'pipe', 'inherit'],
            env: { ...process.env },
        });
        const lines = readline.createInterface({ input: worker.stdout });
        const pending = new Map();
        lines.on('line', (line) => {
            let message;
            try {
                message = JSON.parse(line);
            } catch {
                return;
            }
            const waiter = pending.get(message.id);
            if (!waiter) return;
            pending.delete(message.id);
            waiter(message);
        });
        const call = (id, route, params) => new Promise((resolveCall) => {
            pending.set(id, resolveCall);
            worker.stdin.write(JSON.stringify({ id, route, params, cookies: {} }) + '\n');
        });
        (async () => {
            const searchResult = await call('smoke-1', '/plugin/lx/search', { args: ['发如雪', 'song', 0] });
            check(searchResult.body && searchResult.body.code === 200, 'worker IPC 搜索成功');
            assertValid('search', searchResult.body.value);
            check(searchResult.body.value.items.length > 0, `worker 搜索“发如雪”返回 ${searchResult.body.value.items.length} 条`);
            const statusResult = await call('smoke-2', '/lx/status', {});
            // worker 进程是独立的，没有 Qt 传来的 LX_DATA_DIR，所以这里只验证
            // 路由可达、返回状态对象（inited=false，未导入脚本是预期状态）。
            check(statusResult.body && Array.isArray(statusResult.body.scripts), 'worker /lx/status 路由可达，返回状态对象');
            worker.stdin.end();
            worker.kill();
            resolve();
        })().catch((error) => {
            worker.kill();
            reject(error);
        });
    });

    fs.rmSync(tmp, { recursive: true, force: true });
    console.log('SMOKE PASSED');
}

main().catch((error) => {
    console.error(error.stack || error.message);
    process.exit(1);
});
