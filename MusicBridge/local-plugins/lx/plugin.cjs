'use strict';

/**
 * 洛雪音乐源插件（id: lx），v1.0.0。
 *
 * 作用：把洛雪音乐（LX Music Desktop）的“自定义源”机制搬进 RMD4A 的
 * MusicBridge 插件体系，让 RMD4A 能用洛雪自定义源脚本解析音乐。
 *
 * 协议来源（rhine-lab-music，基于 lyswhut/lx-music-desktop 2.12.6）：
 * - 脚本头注释：`/* @name / @description / @author / @homepage / @version *\/`
 * - 脚本运行时调用 `lx.send('inited', { sources: { kw: { type: 'music',
 *   actions: ['musicUrl'], qualitys: ['128k','320k','flac','flac24bit'] } } })`
 *   声明它能解析哪些平台、哪些动作、哪些音质（见 src/main/modules/userApi/
 *   renderer/preload.js 的 handleInit / supportQualitys / supportActions）。
 * - 播放/歌词/封面时，主程序经 `lx.on('request', handler)` 把
 *   `{ source, action, info: { type, musicInfo } }` 交给脚本，脚本用
 *   `lx.request(url, {...}, callback)` 自己去平台接口取数并回传结果。
 * - `lx.request` / `lx.utils.crypto|buffer|zlib` / `lx.currentScriptInfo` /
 *   `lx.version='2.0.0'` / `lx.env='desktop'` 与桌面端 preload 保持一致，
 *   这样同一份星海等第三方脚本不用改就能跑。
 *
 * 本插件与桌面端的区别：桌面端把脚本跑在隐藏的 Electron 窗口里，本插件
 * 把脚本跑在 Node `vm` 沙箱里（无 DOM、无 Electron、无文件系统访问，
 * 只有上面那套 lx API）；网络走 Node http/https。
 *
 * 检索不靠脚本：脚本只负责“解析播放地址”，检索用移植自 rhine-lab-music
 * musicSdk 的酷我（kw）公开检索接口 —— 酷我是唯一无需 token/签名即可
 * 检索的平台。脚本声明支持 kw 时，检索到的 kw 曲目就能交给脚本解析；
 * 脚本若还支持 kg/tx/wy/mg，本插件 v1 暂不检索这些平台（它们的检索接口
 * 需要签名/token，见 README.md 的“未做”一节），但解析入口已按 source
 * 通用实现：只要曲目带有该平台的 songmid，就能直接走脚本解析。
 *
 * 脚本来源（按优先级）：
 *   1. 插件数据目录（manifest runtime.env LX_DATA_DIR，Qt 会替换成
 *      <应用数据>/plugin-data/lx）里的 `*.js`：由 dispatchRoute 的
 *      /lx/import 写入，或由用户自行放入；其中 state.json 的 activeId
 *      指定的那一份为当前源。
 *   2. 插件目录自带的 user-api.js（随包内置的默认脚本：当前为星海音乐源
 *      v3.2.22；要换别的源，打包前把你的脚本拷成这个名字覆盖即可）。
 * 没有任何脚本时：检索/歌词/封面仍可用，播放会明确报错“未导入自定义源”。
 *
 * 只用 Node 内置模块（http/https/zlib/crypto/vm/fs/path），不依赖
 * node_modules，打包时不需要 esbuild；manifest.runtime.bundled=true。
 */

const http = require('node:http');
const https = require('node:https');
const zlib = require('node:zlib');
const crypto = require('node:crypto');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');

const PROVIDER = 'lx';
const USER_AGENT =
    'Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/69.0.3497.100 Safari/537.36';
const REQUEST_TIMEOUT_MS = 15000;
const SCRIPT_INIT_TIMEOUT_MS = 10000;
// 解析超时 60 秒：LX 桌面端主进程是 20 秒，但插件里没有这个限制；
// 星海的取链是串行的令牌（6s 超时）+ 后端（8s 超时）+ 三域名回退，
// 慢网络下很容易超过 20 秒。60 秒是上限，国内正常网络下一般几秒就回。
const SCRIPT_REQUEST_TIMEOUT_MS = 60000;
// 与桌面端在线导入一致：脚本上限 9,000,000 字节（桌面 UserApiOnlineImportModal 的 9_000_000）。
const MAX_SCRIPT_BYTES = 9000000;
const MAX_RESPONSE_BYTES = 9000000;
// 桌面端自定义源上限 20 个（UserApiModal handleImport）。
const MAX_SCRIPTS = 20;

// LX 桌面端 preload.js 的两张白名单表，原样照搬。
const ALL_SOURCES = ['kw', 'kg', 'tx', 'wy', 'mg', 'local'];
const SUPPORT_QUALITYS = {
    kw: ['128k', '320k', 'flac', 'flac24bit'],
    kg: ['128k', '320k', 'flac', 'flac24bit'],
    tx: ['128k', '320k', 'flac', 'flac24bit'],
    wy: ['128k', '320k', 'flac', 'flac24bit'],
    mg: ['128k', '320k', 'flac', 'flac24bit'],
    local: [],
};
const SUPPORT_ACTIONS = {
    kw: ['musicUrl'],
    kg: ['musicUrl'],
    tx: ['musicUrl'],
    wy: ['musicUrl'],
    mg: ['musicUrl'],
    xm: ['musicUrl'],
    local: ['musicUrl', 'lyric', 'pic'],
};
const QUALITY_TIER = { '128k': 'standard', '320k': 'hq', flac: 'lossless', flac24bit: 'hires' };
const QUALITY_BITRATE = { '128k': 128, '320k': 320, flac: 1411, flac24bit: 4608 };

function fail(code, message, extra) {
    const error = new Error(message);
    error.code = code;
    if (extra) Object.assign(error, extra);
    return error;
}

function isPlainObject(value) {
    return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function decodeName(value) {
    // LX 的 decodeName 用 DOMParser 去 HTML 实体；Node 下用最小实体表等价处理。
    return String(value || '')
        .replace(/&amp;/g, '&')
        .replace(/&lt;/g, '<')
        .replace(/&gt;/g, '>')
        .replace(/&quot;/g, '"')
        .replace(/&#39;/g, "'")
        .replace(/&apos;/g, "'")
        .replace(/&#(\d+);/g, (match, code) => {
            const point = Number(code);
            return point > 0 && point <= 0x10ffff ? String.fromCodePoint(point) : match;
        })
        .replace(/&#x([0-9a-fA-F]+);/g, (match, code) => {
            const point = parseInt(code, 16);
            return point > 0 && point <= 0x10ffff ? String.fromCodePoint(point) : match;
        });
}

function formatPlayTime(seconds) {
    const total = Math.trunc(Number(seconds) || 0);
    const m = Math.trunc(total / 60);
    const s = total % 60;
    return (m === 0 && s === 0 ? '--/--' : String(m).padStart(2, '0') + ':' + String(s).padStart(2, '0'));
}

function parseDurationToMs(interval) {
    // LX 的 interval 是 "mm:ss" 字符串；RMD 的 duration 是毫秒。
    if (typeof interval === 'number') return Math.round(interval * 1000);
    if (typeof interval !== 'string') return 0;
    const parts = interval.split(':').map((part) => Number(part));
    if (parts.some((part) => !Number.isFinite(part))) return 0;
    let seconds = 0;
    for (const part of parts) seconds = seconds * 60 + part;
    return seconds * 1000;
}

/* ------------------------------------------------------------------ */
/* HTTP：给 lx.request 和酷我接口共用的最小实现（needle 的等价行为）。 */
/* ------------------------------------------------------------------ */

function httpRequest(url, options = {}) {
    const method = String(options.method || 'get').toUpperCase();
    const timeout = typeof options.timeout === 'number' && options.timeout > 0
        ? Math.min(options.timeout, 60000)
        : REQUEST_TIMEOUT_MS;
    return new Promise((resolve, reject) => {
        let settled = false;
        const done = (error, result) => {
            if (settled) return;
            settled = true;
            if (error) reject(error);
            else resolve(result);
        };
        const doRequest = (target, redirectsLeft, body) => {
            let parsed;
            try {
                parsed = new URL(target);
            } catch {
                done(fail(400, '请求地址无效'));
                return;
            }
            const isHttps = parsed.protocol === 'https:';
            const transport = isHttps ? https : http;
            const headers = { 'User-Agent': USER_AGENT, ...(options.headers || {}) };
            let payload = null;
            if (body !== undefined && body !== null) {
                if (Buffer.isBuffer(body)) payload = body;
                else if (typeof body === 'string') payload = Buffer.from(body, 'utf8');
                else if (typeof body === 'object') {
                    payload = Buffer.from(JSON.stringify(body), 'utf8');
                    headers['Content-Type'] = headers['Content-Type'] || 'application/json';
                }
                if (payload) headers['Content-Length'] = String(payload.length);
            }
            if (!headers['Accept-Encoding']) headers['Accept-Encoding'] = 'gzip, deflate';
            const request = transport.request(
                {
                    protocol: parsed.protocol,
                    hostname: parsed.hostname,
                    port: parsed.port || (isHttps ? 443 : 80),
                    path: parsed.pathname + parsed.search,
                    method,
                    headers,
                    timeout,
                },
                (response) => {
                    const chunks = [];
                    let received = 0;
                    let tooLarge = false;
                    response.on('data', (chunk) => {
                        received += chunk.length;
                        if (received > MAX_RESPONSE_BYTES) {
                            tooLarge = true;
                            request.destroy(fail(502, '响应过大'));
                            return;
                        }
                        chunks.push(chunk);
                    });
                    response.on('end', () => {
                        if (tooLarge) return;
                        const raw = Buffer.concat(chunks);
                        const location = response.headers.location;
                        if (
                            redirectsLeft > 0 &&
                            location &&
                            [301, 302, 303, 307, 308].includes(response.statusCode)
                        ) {
                            let next;
                            try {
                                next = new URL(location, target).toString();
                            } catch {
                                done(fail(502, '重定向地址无效'));
                                return;
                            }
                            // 303 一律转 GET；其余保持原方法（needle 的默认行为）。
                            if (response.statusCode === 303) {
                                doRequest(next, redirectsLeft - 1, null);
                            } else {
                                doRequest(next, redirectsLeft - 1, body);
                            }
                            return;
                        }
                        const encoding = String(response.headers['content-encoding'] || '').toLowerCase();
                        const decode = (buffer, callback) => {
                            if (encoding.includes('gzip')) zlib.gunzip(buffer, callback);
                            else if (encoding.includes('deflate')) zlib.inflate(buffer, callback);
                            else if (encoding.includes('br')) zlib.brotliDecompress(buffer, callback);
                            else callback(null, buffer);
                        };
                        decode(raw, (error, decoded) => {
                            if (error) {
                                done(fail(502, '响应解压失败'));
                                return;
                            }
                            let text = decoded.toString('utf8');
                            let parsedBody = text;
                            try {
                                parsedBody = JSON.parse(text);
                            } catch {
                                // 不是 JSON 就保留原始字符串（与 needle 一致）。
                            }
                            done(null, {
                                statusCode: response.statusCode,
                                statusMessage: response.statusMessage,
                                headers: response.headers,
                                bytes: decoded.length,
                                raw: decoded,
                                body: parsedBody,
                            });
                        });
                    });
                },
            );
            request.on('timeout', () => request.destroy(fail(504, '请求超时')));
            request.on('error', (error) => done(error.code === 'ECONNREFUSED' ? fail(502, '无法连接服务器') : error));
            if (payload) request.write(payload);
            request.end();
        };
        // form / formData 与 preload.js 一致：form 走 urlencoded，formData 走 multipart。
        if (options.form) {
            const encoded = new URLSearchParams(options.form).toString();
            options.headers = { ...(options.headers || {}), 'Content-Type': 'application/x-www-form-urlencoded' };
            doRequest(url, 5, encoded);
        } else if (options.formData) {
            const boundary = '----RhineLxForm' + crypto.randomBytes(8).toString('hex');
            const parts = [];
            for (const [key, value] of Object.entries(options.formData)) {
                parts.push(Buffer.from(`--${boundary}\r\nContent-Disposition: form-data; name="${key}"\r\n\r\n${value}\r\n`));
            }
            parts.push(Buffer.from(`--${boundary}--\r\n`));
            options.headers = {
                ...(options.headers || {}),
                'Content-Type': `multipart/form-data; boundary=${boundary}`,
            };
            doRequest(url, 5, Buffer.concat(parts));
        } else {
            doRequest(url, 5, options.body);
        }
    });
}

async function httpGetJson(url, headers) {
    const response = await httpRequest(url, { method: 'get', headers });
    if (response.statusCode !== 200) {
        throw fail(502, '上游返回 ' + response.statusCode, { upstreamHttpStatus: response.statusCode });
    }
    if (!isPlainObject(response.body) && !Array.isArray(response.body)) {
        throw fail(502, '上游返回格式无效');
    }
    return response.body;
}

/* ------------------------------------------------------------------ */
/* 洛雪脚本：头注释解析（与 rhine-lab-music userApi/utils.ts 一致）。  */
/* ------------------------------------------------------------------ */

const INFO_NAMES = { name: 24, description: 36, author: 56, homepage: 1024, version: 36 };

function parseScriptInfo(script) {
    const match = /^\/\*[\S\s]+?\*\//.exec(script);
    if (!match) throw fail(400, '无效的自定义源文件：缺少头注释');
    const infos = {};
    for (const line of match[0].split(/\r?\n/)) {
        const result = /^\s?\*\s?@(\w+)\s(.+)$/.exec(line);
        if (!result || INFO_NAMES[result[1]] == null) continue;
        infos[result[1]] = result[2].trim();
    }
    for (const [key, maxLength] of Object.entries(INFO_NAMES)) {
        infos[key] ||= '';
        if (infos[key].length > maxLength) infos[key] = infos[key].substring(0, maxLength) + '...';
    }
    infos.name ||= 'user_api_' + new Date().toLocaleString();
    return infos;
}

function scriptId() {
    return 'user_api_' + Math.random().toString().substring(2, 5) + '_' + Date.now();
}

/* ------------------------------------------------------------------ */
/* 播放域名：从脚本里扫出的 URL host + manifest 白名单判定。           */
/* ------------------------------------------------------------------ */

// 扫脚本全文里的 http(s) URL host（去重、排序）；用于导入时告诉界面该脚本的
// 播放域名是否在白名单内，以及运行期把这些 host 合并进 Qt 的播放白名单。
function extractScriptHosts(script) {
    const hosts = new Set();
    // 1) 完整 URL 里的 host。
    for (const match of String(script || '').matchAll(/https?:\/\/([A-Za-z0-9.-]+)(?::\d+)?/g)) {
        hosts.add(match[1].toLowerCase());
    }
    // 2) 裸域名常量：脚本常把域名拆成字符串常量再拼 URL（如星海的
    //    primary: 'yy1.zddyr.top'、middle: 'zrcdy.dpdns.org'），只认引号里
    //    带至少一个点、TLD 为 2–10 个字母的字符串；文件后缀（.js/.php 等）
    //    不算域名。宁可多扫一个无害 host，也不要漏掉真正的播放域名。
    const FILE_SUFFIX = new Set([
        'js', 'cjs', 'mjs', 'json', 'php', 'html', 'htm', 'css', 'png', 'jpg', 'jpeg', 'gif', 'webp', 'svg',
        'mp3', 'flac', 'wav', 'ogg', 'm4a', 'aac', 'opus', 'mp4', 'webm', 'txt', 'md', 'lock', 'map',
        'ts', 'tsx', 'jsx', 'vue', 'less', 'scss', 'xml', 'yaml', 'yml', 'toml', 'ini', 'cfg', 'log',
        'apk', 'exe', 'dll', 'so', 'zip', 'gz', 'tar', 'pdf', 'woff', 'woff2', 'ttf', 'otf', 'eot', 'ico',
    ]);
    for (const match of String(script || '').matchAll(/['"`]([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+)['"`]/g)) {
        const value = match[1].toLowerCase();
        const tld = value.split('.').pop();
        if (/^[a-z]{2,10}$/.test(tld) && !FILE_SUFFIX.has(tld) && !/^\d+\.\d+\.\d+\.\d+$/.test(value)) {
            hosts.add(value);
        }
    }
    return [...hosts].sort();
}

let cachedManifestMedia = null;
function manifestMedia() {
    if (cachedManifestMedia) return cachedManifestMedia;
    try {
        cachedManifestMedia =
            JSON.parse(fs.readFileSync(path.join(__dirname, 'manifest.json'), 'utf8')).media || {};
    } catch {
        cachedManifestMedia = {};
    }
    return cachedManifestMedia;
}

// 与 Qt/src/AudioPlayer.cpp allowsMediaEndpoint 完全一致的匹配规则：
// 精确匹配，或 *.domain 后缀匹配（不支持 '*' 通配）。
function hostAllowed(url) {
    let host = '';
    try {
        host = new URL(String(url || '')).hostname.toLowerCase();
    } catch {
        return false;
    }
    if (!host) return false;
    return (manifestMedia().hosts || []).some(
        (pattern) => pattern === host || (pattern.startsWith('*.') && host.endsWith(pattern.slice(1))),
    );
}

function playbackHosts() {
    return manifestMedia().hosts || [];
}

function hostOf(url) {
    try {
        return new URL(String(url || '')).hostname;
    } catch {
        return '';
    }
}

// 最近一次播放解析记录（供诊断面板）：只记 host 与错误文本，不记完整 URL
//（query 里可能有签名）；/lx/status 返回时去掉 url 字段。
let lastResolve = null;
function recordResolve(record) {
    lastResolve = { at: Date.now(), ...record };
    return lastResolve;
}
function sanitizedLastResolve() {
    if (!lastResolve) return null;
    const { url, ...rest } = lastResolve;
    return rest;
}

/* ------------------------------------------------------------------ */
/* 洛雪脚本运行时：vm 沙箱 + lx API（对齐桌面端 preload.js）。        */
/* ------------------------------------------------------------------ */

const ALL_ACTIONS = ['musicUrl', 'lyric', 'pic'];

function verifyLyricInfo(info) {
    if (!isPlainObject(info) || typeof info.lyric !== 'string') throw new Error('failed');
    if (info.lyric.length > 51200) throw new Error('failed');
    return {
        lyric: info.lyric,
        tlyric: typeof info.tlyric === 'string' && info.tlyric.length < 5120 ? info.tlyric : null,
        rlyric: typeof info.rlyric === 'string' && info.rlyric.length < 5120 ? info.rlyric : null,
        lxlyric: typeof info.lxlyric === 'string' && info.lxlyric.length < 8192 ? info.lxlyric : null,
    };
}

class LxScriptRuntime {
    constructor(info, script) {
        this.info = info;
        this.script = script;
        this.sources = null;
        this.requestHandler = null;
        this.inited = false;
        this.initError = null;
        this.updateAlert = null;
        this.initPromise = null;
        // 脚本自己的 console 输出（星海会打连通性自检）：留最近 100 行，
        // /lx/status 能看到，出问题不用猜。只记文本，不记敏感内容——
        // 脚本日志里不应出现令牌/密钥，万一出现也只保留在内存里，不落盘。
        this.logs = [];
    }

    logLine(level, args) {
        const text = args.map((value) => {
            try {
                return typeof value === 'string' ? value : JSON.stringify(value);
            } catch {
                return String(value);
            }
        }).join(' ');
        this.logs.push(`[${level}] ${text}`.slice(0, 500));
        if (this.logs.length > 100) this.logs.splice(0, this.logs.length - 100);
    }

    async init() {
        if (this.initPromise) return this.initPromise;
        this.initPromise = (async () => {
            const context = { console: { log: (...args) => runtime.logLine('log', args), warn: (...args) => runtime.logLine('warn', args), error: (...args) => runtime.logLine('error', args), info: (...args) => runtime.logLine('info', args), debug: (...args) => runtime.logLine('debug', args) } };
            const runtime = this;
            const lx = {
                EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
                request(url, options, callback) {
                    if (typeof options === 'function') {
                        callback = options;
                        options = {};
                    }
                    options = options || {};
                    let aborted = false;
                    let requestHandle = null;
                    const promise = httpRequest(url, options)
                        .then((response) => {
                            if (aborted) return;
                            callback.call(null, null, {
                                statusCode: response.statusCode,
                                statusMessage: response.statusMessage,
                                headers: response.headers,
                                bytes: response.bytes,
                                raw: response.raw,
                                body: response.body,
                            }, response.body);
                        })
                        .catch((error) => {
                            if (aborted) return;
                            callback.call(null, error, null, null);
                        });
                    requestHandle = promise;
                    void requestHandle;
                    return () => {
                        aborted = true;
                    };
                },
                send(eventName, data) {
                    return new Promise((resolve, reject) => {
                        if (eventName === 'inited') {
                            if (runtime.inited) return reject(new Error('Script is inited'));
                            runtime.inited = true;
                            try {
                                runtime.sources = runtime.normalizeSources(data);
                            } catch (error) {
                                runtime.initError = error.message;
                                return reject(error);
                            }
                            return resolve();
                        }
                        if (eventName === 'updateAlert') {
                            if (runtime.updateAlert) return reject(new Error('The update alert can only be called once.'));
                            if (!data || typeof data !== 'object' || typeof data.log !== 'string') {
                                return reject(new Error('log is required.'));
                            }
                            runtime.updateAlert = {
                                log: data.log.length > 1024 ? data.log.substring(0, 1024) + '...' : data.log,
                                updateUrl: typeof data.updateUrl === 'string' ? data.updateUrl : '',
                            };
                            return resolve();
                        }
                        return reject(new Error('The event is not supported: ' + eventName));
                    });
                },
                on(eventName, handler) {
                    if (eventName !== 'request') {
                        return Promise.reject(new Error('The event is not supported: ' + eventName));
                    }
                    runtime.requestHandler = handler;
                    return Promise.resolve();
                },
                utils: {
                    crypto: {
                        aesEncrypt(buffer, mode, key, iv) {
                            const cipher = crypto.createCipheriv(mode, key, iv);
                            return Buffer.concat([cipher.update(buffer), cipher.final()]);
                        },
                        rsaEncrypt(buffer, key) {
                            const padded = Buffer.concat([Buffer.alloc(128 - buffer.length), buffer]);
                            return crypto.publicEncrypt({ key, padding: crypto.constants.RSA_NO_PADDING }, padded);
                        },
                        randomBytes(size) {
                            return crypto.randomBytes(size);
                        },
                        md5(str) {
                            return crypto.createHash('md5').update(str).digest('hex');
                        },
                    },
                    buffer: {
                        from(...args) {
                            return Buffer.from(...args);
                        },
                        bufToString(buf, format) {
                            return Buffer.from(buf, 'binary').toString(format);
                        },
                    },
                    zlib: {
                        inflate(buf) {
                            return new Promise((resolve, reject) => {
                                zlib.inflate(buf, (error, data) => (error ? reject(new Error(error.message)) : resolve(data)));
                            });
                        },
                        deflate(data) {
                            return new Promise((resolve, reject) => {
                                zlib.deflate(data, (error, buf) => (error ? reject(new Error(error.message)) : resolve(buf)));
                            });
                        },
                    },
                },
                currentScriptInfo: {
                    name: this.info.name,
                    description: this.info.description,
                    version: this.info.version,
                    author: this.info.author,
                    homepage: this.info.homepage,
                    rawScript: this.script,
                },
                version: '2.0.0',
                env: 'desktop',
            };
            context.lx = lx;
            context.setTimeout = setTimeout;
            context.clearTimeout = clearTimeout;
            context.setInterval = setInterval;
            context.clearInterval = clearInterval;
            context.Buffer = Buffer;
            context.URL = URL;
            context.URLSearchParams = URLSearchParams;
            context.TextEncoder = TextEncoder;
            context.TextDecoder = TextDecoder;
            context.atob = (data) => Buffer.from(String(data), 'base64').toString('binary');
            context.btoa = (data) => Buffer.from(String(data), 'binary').toString('base64');
            context.JSON = JSON;
            context.Math = Math;
            context.Date = Date;
            context.RegExp = RegExp;
            context.Error = Error;
            context.Promise = Promise;
            context.Array = Array;
            context.Object = Object;
            context.String = String;
            context.Number = Number;
            context.Boolean = Boolean;
            context.Map = Map;
            context.Set = Set;
            const sandbox = vm.createContext(context);
            try {
                vm.runInContext(this.script, sandbox, { timeout: SCRIPT_INIT_TIMEOUT_MS, filename: 'lx-user-api.js' });
            } catch (error) {
                this.initError = String(error && error.message ? error.message : error);
                throw fail(502, '自定义源脚本执行失败：' + this.initError);
            }
            // 脚本是异步初始化的（lx.send('inited') 在脚本顶层 await 之后才发生）：
            // 等 inited 或报错，最多等 SCRIPT_INIT_TIMEOUT_MS。
            const started = Date.now();
            while (!this.inited && !this.initError) {
                if (Date.now() - started > SCRIPT_INIT_TIMEOUT_MS) {
                    throw fail(504, '自定义源脚本初始化超时（未调用 lx.send("inited")）');
                }
                await new Promise((resolve) => setTimeout(resolve, 25));
            }
            if (this.initError) throw fail(502, '自定义源脚本初始化失败：' + this.initError);
            if (!this.sources) throw fail(502, '自定义源脚本未声明可用音源');
            if (!this.requestHandler) throw fail(502, '自定义源脚本未注册 request 处理');
            return true;
        })();
        return this.initPromise;
    }

    normalizeSources(data) {
        // 与 preload.js handleInit 完全一致的过滤逻辑。
        if (!data || !isPlainObject(data.sources)) throw new Error('Missing required parameter init info');
        const sources = {};
        for (const source of ALL_SOURCES) {
            const userSource = data.sources[source];
            if (!userSource || userSource.type !== 'music') continue;
            const qualitys = SUPPORT_QUALITYS[source];
            const actions = SUPPORT_ACTIONS[source];
            sources[source] = {
                type: 'music',
                actions: actions.filter((action) => (userSource.actions || []).includes(action)),
                qualitys: qualitys.filter((quality) => (userSource.qualitys || []).includes(quality)),
            };
        }
        if (!Object.keys(sources).length) throw new Error('No supported music source declared');
        return sources;
    }

    supports(source, action, quality) {
        const entry = this.sources && this.sources[source];
        if (!entry) return false;
        if (!entry.actions.includes(action)) return false;
        if (quality && !entry.qualitys.includes(quality)) return false;
        return true;
    }

    async request(source, action, info) {
        await this.init();
        if (!this.supports(source, action, action === 'musicUrl' ? info.type : undefined)) {
            throw fail(404, `自定义源不支持 ${source} 的 ${action}` + (info.type ? `（${info.type}）` : ''));
        }
        const result = await new Promise((resolve, reject) => {
            const timer = setTimeout(() => reject(fail(504, '自定义源解析超时')), SCRIPT_REQUEST_TIMEOUT_MS);
            let settled = false;
            Promise.resolve()
                .then(() => this.requestHandler.call(null, { source, action, info }))
                .then((response) => {
                    if (settled) return;
                    settled = true;
                    clearTimeout(timer);
                    resolve(response);
                })
                .catch((error) => {
                    if (settled) return;
                    settled = true;
                    clearTimeout(timer);
                    reject(error);
                });
        });
        if (action === 'musicUrl') {
            if (typeof result !== 'string' || result.length > 2048 || !/^https?:/.test(result)) {
                throw fail(502, '自定义源返回的播放地址无效');
            }
            return result;
        }
        if (action === 'lyric') return verifyLyricInfo(result);
        if (action === 'pic') {
            if (typeof result !== 'string' || result.length > 2048 || !/^https?:/.test(result)) {
                throw fail(502, '自定义源返回的封面地址无效');
            }
            return result;
        }
        return result;
    }
}

/* ------------------------------------------------------------------ */
/* 脚本存储：插件数据目录 + 随包 user-api.js。                        */
/* ------------------------------------------------------------------ */

function dataDir(host) {
    const env = (host && typeof host.env === 'function' && host.env()) || {};
    return env.LX_DATA_DIR || path.join(__dirname, 'data');
}

function stateFile(host) {
    return path.join(dataDir(host), 'state.json');
}

function readState(host) {
    try {
        const raw = fs.readFileSync(stateFile(host), 'utf8');
        const state = JSON.parse(raw);
        if (isPlainObject(state) && Array.isArray(state.scripts)) return state;
    } catch {
        // 无状态文件 = 未导入过脚本。
    }
    return { scripts: [], activeId: null };
}

function writeState(host, state) {
    fs.mkdirSync(dataDir(host), { recursive: true });
    fs.writeFileSync(stateFile(host), JSON.stringify(state, null, 2) + '\n', 'utf8');
}

function listStoredScripts(host) {
    const dir = dataDir(host);
    const state = readState(host);
    const byId = new Map(state.scripts.map((entry) => [entry.id, entry]));
    if (fs.existsSync(dir)) {
        for (const name of fs.readdirSync(dir)) {
            if (!name.endsWith('.js')) continue;
            const id = name.slice(0, -3);
            if (!byId.has(id)) {
                try {
                    const info = parseScriptInfo(fs.readFileSync(path.join(dir, name), 'utf8'));
                    byId.set(id, { id, ...info, file: name, addedAt: 0 });
                } catch {
                    // 头注释不合法的文件不参与选择。
                }
            }
        }
    }
    return [...byId.values()].sort((a, b) => (b.addedAt || 0) - (a.addedAt || 0));
}

function bundledScriptPath() {
    return path.join(__dirname, 'user-api.js');
}

// 指定脚本的 URL host 列表：已导入的读数据目录文件，未指定（随包脚本）读 user-api.js。
function scriptHosts(host, entry) {
    try {
        const file = entry ? path.join(dataDir(host), entry.file) : bundledScriptPath();
        return extractScriptHosts(fs.readFileSync(file, 'utf8'));
    } catch {
        return [];
    }
}

// 模块级单例：Registry 每次请求都会重新 create(host)，脚本运行时跨请求复用。
let cachedRuntime = null;
let cachedRuntimeKey = '';

async function loadRuntime(host) {
    const dir = dataDir(host);
    const scripts = listStoredScripts(host);
    const state = readState(host);
    let chosen = scripts.find((entry) => entry.id === state.activeId) || scripts[0] || null;
    let scriptText = '';
    let info = null;
    let origin = 'none';
    if (chosen) {
        try {
            scriptText = fs.readFileSync(path.join(dir, chosen.file), 'utf8');
        } catch {
            chosen = null;
            scriptText = '';
        }
    }
    if (chosen) {
        info = { name: chosen.name, description: chosen.description, author: chosen.author, homepage: chosen.homepage, version: chosen.version };
        origin = 'stored:' + chosen.id;
    } else if (fs.existsSync(bundledScriptPath())) {
        scriptText = fs.readFileSync(bundledScriptPath(), 'utf8');
        info = parseScriptInfo(scriptText);
        origin = 'bundled';
    }
    if (!scriptText) return null;
    const key = origin + ':' + crypto.createHash('sha256').update(scriptText).digest('hex');
    if (cachedRuntime && cachedRuntimeKey === key) return cachedRuntime;
    const runtime = new LxScriptRuntime(info, scriptText);
    cachedRuntime = runtime;
    cachedRuntimeKey = key;
    cachedRuntime.origin = origin;
    cachedRuntime.scriptId = chosen ? chosen.id : 'bundled';
    await runtime.init();
    return runtime;
}

function requireRuntime(host) {
    return loadRuntime(host).then((runtime) => {
        if (!runtime) {
            throw fail(
                404,
                '未导入洛雪自定义源脚本：播放解析需要先导入星海等自定义源 .js（见插件 README.md）',
                { errorKey: 'lx.no-script' },
            );
        }
        return runtime;
    });
}

function invalidateRuntime() {
    cachedRuntime = null;
    cachedRuntimeKey = '';
}

/* ------------------------------------------------------------------ */
/* 酷我检索 / 详情 / 歌词 / 封面（移植自 rhine-lab-music musicSdk/kw）。*/
/* ------------------------------------------------------------------ */

const KUWO_SEARCH_URL =
    'http://search.kuwo.cn/r.s?client=kt&all={q}&pn={page}&rn={limit}&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1';
const KUWO_HEADERS = { Referer: 'http://www.kuwo.cn/' };

function kwTypesFromMinfo(minfo) {
    // LX kw/musicSearch.js 的 N_MINFO 解析：bitrate 4000→flac24bit，2000→flac，
    // 320→320k，128→128k。注意上游偶尔会返回 level:ff 等别名，只认 bitrate。
    const types = [];
    const seen = new Set();
    for (const part of String(minfo || '').split(';')) {
        const match = /level:(\w+),bitrate:(\d+),format:(\w+),size:([\w.]+)/.exec(part);
        if (!match) continue;
        let type = null;
        if (match[2] === '4000') type = 'flac24bit';
        else if (match[2] === '2000') type = 'flac';
        else if (match[2] === '320') type = '320k';
        else if (match[2] === '128') type = '128k';
        if (type && !seen.has(type)) {
            seen.add(type);
            types.push({ type, size: match[4] });
        }
    }
    return types.reverse();
}

function kwTrackToEntity(info) {
    const songmid = String(info.MUSICRID || '').replace('MUSIC_', '');
    const name = decodeName(info.SONGNAME || '');
    const singer = decodeName(info.ARTIST || '').replace(/&/g, '、');
    const albumName = decodeName(info.ALBUM || '');
    const durationMs = parseDurationToMs(formatPlayTime(parseInt(info.DURATION, 10) || 0));
    const artists = singer
        ? singer.split('、').filter(Boolean).map((part) => ({ id: String(info.ARTISTID || ''), name: part }))
        : [];
    return {
        provider: PROVIDER,
        kind: 'song',
        id: 'kw_' + songmid,
        key: 'lx:song:kw_' + songmid,
        title: name,
        artist: singer,
        artists,
        album: albumName,
        albumID: decodeName(info.ALBUMID || ''),
        duration: durationMs,
        extensions: {
            lxSource: 'kw',
            songmid,
            albumName,
            interval: formatPlayTime(parseInt(info.DURATION, 10) || 0),
            types: kwTypesFromMinfo(info.N_MINFO),
        },
    };
}

// 检索结果缓存：Qt 调 songs/detail 时只传 id，不传实体。songs 先查这张表，
// 命中就不必再调详情接口——酷我详情接口（songinfoandlrc）实测不稳定，
// 同一首歌有时 songName/album 为空、有时 data 为 null，缓存是最可靠的来源。
// worker 进程常驻，表随进程走；上限 1000 条，满了删最早的。
const searchCache = new Map();
function cacheSearchEntities(entities) {
    for (const entity of entities || []) {
        if (!entity || !entity.id) continue;
        searchCache.set(entity.id, entity);
        if (searchCache.size > 1000) searchCache.delete(searchCache.keys().next().value);
    }
}
function entityToTrack(entity) {
    return {
        provider: PROVIDER,
        kind: 'song',
        id: entity.id,
        key: entity.key,
        title: entity.title || '',
        artist: entity.artist || '',
        artists: Array.isArray(entity.artists) ? entity.artists : [],
        album: entity.album || '',
        albumID: entity.albumID || '',
        duration: entity.duration || 0,
        cover: entity.cover || '',
        extensions: entity.extensions || {},
    };
}

async function kwSearch(text, page, limit, retry = 0) {
    if (retry > 2) throw fail(502, '酷我检索失败：重试次数已用完');
    const url = KUWO_SEARCH_URL.replace('{q}', encodeURIComponent(text))
        .replace('{page}', String(page - 1))
        .replace('{limit}', String(limit));
    const body = await httpGetJson(url, KUWO_HEADERS);
    if (!body || (body.TOTAL !== '0' && body.SHOW === '0')) {
        return kwSearch(text, page, limit, retry + 1);
    }
    const list = Array.isArray(body.abslist) ? body.abslist : [];
    const items = [];
    let rawCount = 0;
    for (const info of list) {
        rawCount += 1;
        if (!info.N_MINFO) continue;
        const entity = kwTrackToEntity(info);
        if (entity.title) items.push(entity);
    }
    const total = parseInt(body.TOTAL, 10) || 0;
    return {
        items,
        rawCount,
        total,
        more: page * limit < total,
    };
}

/* 跨平台找歌：别的平台的歌没有 kw songmid，洛雪做默认解析器时先按
// 歌名+歌手在酷我里找最匹配的一首（对应桌面版 getOtherSource 的思路），
// 再用它的 songmid 解析。匹配要严：标题必须沾边、歌手必须沾边，否则
// 宁可失败回退平台自身，也不播错歌。 */
function normalizeForMatch(text) {
    return String(text || '')
        .toLowerCase()
        .replace(/\(.*?\)|（.*?）|\[.*?\]|【.*?】/g, '') // 去掉括号里的版本备注
        .replace(/[^\p{L}\p{N}]+/gu, ''); // 只留字母数字（中日韩 + 拉丁 + 数字）
}

function artistParts(text) {
    return String(text || '')
        .split(/[、,&/／]+/)
        .map((part) => normalizeForMatch(part))
        .filter(Boolean);
}

function matchScore(want, got) {
    const wt = normalizeForMatch(want.title);
    const gt = normalizeForMatch(got.title);
    let titleScore = 0;
    if (wt && wt === gt) titleScore = 3;
    else if (wt && gt && (gt.includes(wt) || wt.includes(gt))) titleScore = 2;
    const wantArtists = artistParts(want.artist);
    const gotArtists = artistParts(got.artist);
    let artistScore = 0;
    if (wantArtists.length && gotArtists.length) {
        if (wantArtists.some((a) => gotArtists.includes(a))) artistScore = 2;
        else if (wantArtists.some((a) => gotArtists.some((b) => b.includes(a) || a.includes(b)))) artistScore = 1;
    }
    let albumScore = 0;
    const wal = normalizeForMatch(want.album);
    const gal = normalizeForMatch(got.album);
    if (wal && gal && wal === gal) albumScore = 1;
    let durationScore = 0;
    if (want.durationMs > 0 && got.durationMs > 0 && Math.abs(want.durationMs - got.durationMs) <= 2000) {
        durationScore = 1;
    }
    return {
        titleScore, artistScore, albumScore, durationScore,
        total: titleScore + artistScore + albumScore + durationScore,
    };
}

function matchAccepted(want, score) {
    if (score.titleScore < 2) return false;
    if (artistParts(want.artist).length > 0) {
        return score.artistScore >= 1 && score.total >= 4;
    }
    return score.titleScore === 3;
}

async function matchKwTrack(want) {
    const query = [want.title, want.artist].filter(Boolean).join(' ').trim();
    if (!query) return null;
    const result = await kwSearch(query, 1, 10);
    let best = null;
    let bestScore = null;
    for (const entity of result.items || []) {
        const got = {
            title: entity.title || '',
            artist: entity.artist || '',
            album: entity.album || '',
            durationMs: Number(entity.duration || 0),
        };
        const score = matchScore(want, got);
        if (!matchAccepted(want, score)) continue;
        if (!bestScore || score.total > bestScore.total) {
            bestScore = score;
            best = {
                title: got.title, artist: got.artist, album: got.album,
                duration: got.durationMs, songmid: (entity.extensions || {}).songmid || '',
                score: score.total,
            };
        }
    }
    if (!best || !best.songmid) return null;
    // 命中后进检索缓存，后续 songs/detail 只传 id 也能取到实体。
    const cached = (result.items || []).find((entity) => (entity.extensions || {}).songmid === best.songmid);
    if (cached) cacheSearchEntities([cached]);
    return best;
}

async function kwSonginfoAndLrc(songmid, retry = 0) {
    // 注意：www.kuwo.cn/api/www/music/musicInfo 需要 kw_token 才会放行，
    // 实测无 token 直接报 {"success":false,"message":"The request is illegal!"}，
    // 且首页现在也不稳定返回 kw_token，所以不用它。
    // 改用移动端 songinfoandlrc（LX kw/lyric.js 旧版 getLyric 用的同一接口），
    // 无需 token。注意该接口实测不稳定：同一首歌有时 songName/album 为空，
    // 有时 data 为 null，所以这里只原样返回、不抛错，由调用方决定回退；
    // data 缺失时重试 2 次（间隔 500ms），实测偶发性空响应能重试回来。
    const body = await httpGetJson(
        `http://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=${encodeURIComponent(songmid)}`,
        KUWO_HEADERS,
    );
    const data = (body && body.data) || null;
    if ((!data || !data.songinfo) && retry < 2) {
        await new Promise((resolve) => setTimeout(resolve, 500));
        return kwSonginfoAndLrc(songmid, retry + 1);
    }
    return data;
}

async function kwMusicInfo(songmid) {
    const data = await kwSonginfoAndLrc(songmid);
    const detail = data && data.songinfo;
    if (!detail) throw fail(502, '酷我曲目详情获取失败');
    // 歌名/专辑可能为空（上游不稳定），不为空时才可信；为空由调用方回退。
    return {
        name: detail.songName || '',
        artist: detail.artist || '',
        album: detail.album || '',
        albumId: detail.albumId || '',
        duration: Number(detail.duration || 0),
        pic: detail.pic || '',
        lrclist: Array.isArray(data.lrclist) ? data.lrclist : [],
    };
}

async function kwPic(songmid) {
    const response = await httpRequest(
        `http://artistpicserver.kuwo.cn/pic.web?corp=kuwo&type=rid_pic&pictype=500&size=500&rid=${encodeURIComponent(songmid)}`,
        { method: 'get', headers: KUWO_HEADERS },
    );
    const url = typeof response.body === 'string' ? response.body.trim() : '';
    return /^https?:/.test(url) ? url : null;
}

// LX kw/util.js decodeLyric：歌词是 zlib 压缩后 base64 再异或 'yeelion' 的密文。
const LYRIC_KEY = Buffer.from('yeelion');

async function decodeKwLyric(raw) {
    const buf = Buffer.isBuffer(raw) ? raw : Buffer.from(raw);
    if (buf.toString('utf8', 0, 10).toLowerCase() !== 'tp=content') return '';
    const headerEnd = buf.indexOf('\r\n\r\n');
    if (headerEnd < 0) return '';
    const inflated = await new Promise((resolve, reject) => {
        zlib.inflate(buf.subarray(headerEnd + 4), (error, data) => (error ? reject(error) : resolve(data)));
    });
    const base64 = Buffer.from(inflated.toString('utf8'), 'base64');
    const output = new Uint8Array(base64.length);
    for (let i = 0; i < base64.length; i++) output[i] = base64[i] ^ LYRIC_KEY[i % LYRIC_KEY.length];
    return Buffer.from(output).toString('utf8');
}

function parseLrcText(lrc) {
    // 与 MusicBridge/lyrics-format.cjs 的 parseLrc 同规则的轻量版：只做时间戳解析，
    // 最终仍交给 normalizeLyrics 生成标准文档。
    return String(lrc || '');
}

function trackFromId(id) {
    const match = /^kw_(\d+)$/.exec(String(id || ''));
    if (!match) return null;
    return { lxSource: 'kw', songmid: match[1] };
}

function trackToMusicInfo(track) {
    // 交给洛雪脚本的 musicInfo：与 LX 桌面端一致的字段名。
    const extensions = (track && track.extensions) || {};
    const songmid = extensions.songmid || trackFromId(track && track.id)?.songmid || '';
    return {
        name: track.title || '',
        singer: track.artist || '',
        albumName: track.album || extensions.albumName || '',
        songmid,
        source: extensions.lxSource || 'kw',
        interval: extensions.interval || formatPlayTime(Math.round((track.duration || 0) / 1000)),
        img: track.cover || '',
    };
}

function qualityForRequest(qualityId) {
    if (QUALITY_TIER[qualityId]) return qualityId;
    // 应用侧音质档位（各平台 qualityOptions 的 id）→ LX 音质：
    // 洛雪做默认解析器后，别的平台（如塞壬）的档位（lossless/original 等）
    // 也会传进来，按档位映射后再由 pickSupportedQuality 按脚本能力降档。
    if (TIER_TO_QUALITY[qualityId]) return TIER_TO_QUALITY[qualityId];
    return '320k';
}

// 应用档位 → LX 音质（与 QUALITY_TIER 反向）。
const TIER_TO_QUALITY = {
    standard: '128k', hq: '320k', lossless: 'flac', hires: 'flac24bit', master: 'flac24bit', original: 'flac24bit',
};

/* 音质回退：脚本只声明到 flac 时，应用要 flac24bit 不能直接失败——
// 降到脚本支持的最高音质（flac24bit → flac → 320k → 128k）。都不支持时
// 返回原值，让 runtime.request 按原样报“不支持”错误。 */
const QUALITY_LADDER = ['flac24bit', 'flac', '320k', '128k'];
function pickSupportedQuality(runtime, source, requested) {
    const start = QUALITY_LADDER.indexOf(requested);
    const candidates = start >= 0 ? QUALITY_LADDER.slice(start) : QUALITY_LADDER;
    for (const quality of candidates) {
        if (runtime.supports(source, 'musicUrl', quality)) return quality;
    }
    return requested;
}

/* ------------------------------------------------------------------ */
/* 插件入口：dispatchNative / dispatchRoute。                         */
/* ------------------------------------------------------------------ */

function normalizeLyricsDocument(lrcText, tlyricText) {
    const { normalizeLyrics } = require('../../lyrics-format.cjs');
    // 酷我 lrcx 歌词带逐字时间标签 <2646,-2646>发<4116,-1176>如…，LX 的做法是
    // 先去掉这些标签再按行解析（kw/lyric.js：lyric.replace(wordTimeAll, '')），
    // 否则行文本会把标签原样显示出来。
    const stripWordTime = (text) => String(text || '').replace(/<(-?\d+),(-?\d+)(?:,-?\d+)?>/g, '');
    const result = normalizeLyrics('lx', {
        lrc: { lyric: stripWordTime(lrcText), tlyric: stripWordTime(tlyricText || '') },
    });
    if (!result || !result.document) return null;
    result.document.source = 'lx';
    return result.document;
}

const OPERATIONS = {
    search: true,
    songs: true,
    detail: true,
    playback: true,
    lyrics: true,
    capabilities: true,
};

async function dispatchNative(operation, args) {
    switch (operation) {
        case 'capabilities': {
            return {
                search: true,
                suggest: false,
                resolveLink: false,
                detail: true,
                playback: true,
                preview: false,
                lyrics: true,
                account: false,
                login: false,
                vip: false,
                discover: false,
                categories: false,
                userPlaylists: false,
                likedSongs: false,
                likedAlbums: false,
                mv: false,
                officialPlayback: false,
                alternativeSource: false,
            };
        }
        case 'search': {
            const [text, kind, offset] = args || [];
            const query = String(text || '').trim();
            if (!query) return { items: [], rawCount: 0, total: 0, more: false };
            if (kind && kind !== 'song') return { items: [], rawCount: 0, total: 0, more: false };
            const limit = 30;
            const page = Math.floor((Number(offset) || 0) / limit) + 1;
            const result = await kwSearch(query, page, limit);
            cacheSearchEntities(result.items);
            return result;
        }
        case 'songs': {
            const [ids] = args || [];
            const result = [];
            for (const id of Array.isArray(ids) ? ids : []) {
                const parsed = trackFromId(id);
                if (!parsed) continue;
                // 首选缓存：正常流程一定先搜后取，缓存里有完整实体。
                const cached = searchCache.get('kw_' + parsed.songmid);
                if (cached) {
                    result.push(entityToTrack(cached));
                    continue;
                }
                try {
                    const detail = await kwMusicInfo(parsed.songmid);
                    // 歌名为空时用歌词首行兜底：首行一般是 "<歌名> - <歌手> (英文名)"。
                    let name = decodeName(detail.name || '');
                    if (!name && detail.lrclist.length > 0) {
                        const match = /^(.+?)\s+-\s+/.exec(String(detail.lrclist[0].lineLyric || ''));
                        if (match) name = match[1].trim();
                    }
                    if (!name) continue; // 歌名拿不到就跳过这条，不返回空标题曲目。
                    const singer = decodeName(detail.artist || '').replace(/&/g, '、');
                    result.push({
                        provider: PROVIDER,
                        kind: 'song',
                        id: 'kw_' + parsed.songmid,
                        key: 'lx:song:kw_' + parsed.songmid,
                        title: name,
                        artist: singer,
                        artists: singer
                            ? singer.split('、').filter(Boolean).map((part) => ({ id: '', name: part }))
                            : [],
                        album: decodeName(detail.album || ''),
                        albumID: String(detail.albumId || ''),
                        duration: Number(detail.duration || 0) * 1000 || 0,
                        cover: detail.pic || '',
                        extensions: {
                            lxSource: 'kw',
                            songmid: parsed.songmid,
                            albumName: decodeName(detail.album || ''),
                            interval: formatPlayTime(Number(detail.duration || 0)),
                        },
                    });
                } catch {
                    // 单条详情失败不拖垮整批。
                }
            }
            return result;
        }
        case 'detail': {
            const [ref] = args || [];
            const entity = ref && ref.kind === 'song'
                ? {
                      provider: PROVIDER,
                      kind: 'song',
                      id: String(ref.id || ''),
                      key: 'lx:song:' + String(ref.id || ''),
                      title: ref.title || '',
                      artist: ref.artist || '',
                      artists: Array.isArray(ref.artists) ? ref.artists : [],
                      album: ref.album || '',
                      duration: ref.duration || 0,
                      cover: ref.cover || '',
                      extensions: (ref.extensions || {}),
                  }
                : null;
            if (!entity) throw fail(400, '洛雪音乐源暂不支持该详情类型');
            return [entity, [], []];
        }
        case 'playback': {
            const [track, qualityId] = args || [];
            if (!track || !track.id) throw fail(400, '缺少播放曲目');
            const runtime = await requireRuntime(this.host);
            const musicInfo = trackToMusicInfo(track);
            const source = musicInfo.source || 'kw';
            const requestedQuality = qualityForRequest(qualityId);
            const quality = pickSupportedQuality(runtime, source, requestedQuality);
            const started = Date.now();
            try {
                const url = await runtime.request(source, 'musicUrl', { type: quality, musicInfo });
                const host = hostOf(url);
                recordResolve({
                    title: track.title || '', artist: track.artist || '', source, quality, requestedQuality, url, host,
                    hostAllowed: hostAllowed(url), ok: true, error: '', ms: Date.now() - started,
                });
                return {
                    url,
                    tier: QUALITY_TIER[quality] || 'hq',
                    qualityId: quality,
                    providerTier: quality,
                    format: quality === 'flac' || quality === 'flac24bit' ? 'flac' : 'mp3',
                    bitrate: QUALITY_BITRATE[quality] || 320,
                };
            } catch (error) {
                recordResolve({
                    title: track.title || '', artist: track.artist || '', source, quality, requestedQuality, url: '', host: '',
                    hostAllowed: false, ok: false,
                    error: error && error.message ? error.message : String(error), ms: Date.now() - started,
                });
                throw error;
            }
        }
        case 'lyrics': {
            const [track] = args || [];
            if (!track || !track.id) return null;
            // 先问脚本（脚本声明 lyric 时，如 local 源）；脚本无歌词则回退酷我歌词接口。
            const parsed = trackFromId(track.id) || { songmid: (track.extensions || {}).songmid, lxSource: 'kw' };
            const runtime = await loadRuntime(this.host).catch(() => null);
            if (runtime) {
                try {
                    const musicInfo = trackToMusicInfo(track);
                    const lyric = await runtime.request(musicInfo.source || 'kw', 'lyric', { musicInfo });
                    if (lyric && lyric.lyric) {
                        const document = normalizeLyricsDocument(lyric.lyric, lyric.tlyric || '');
                        if (document) return document;
                    }
                } catch {
                    // 脚本无歌词 / 不支持 lyric，继续走酷我接口。
                }
            }
            if (!parsed || !parsed.songmid) return null;
            try {
                const response = await httpRequest(
                    `http://mlyric.kuwo.cn/mobi.s?f=web&type=lyric&lrcx=1&rid=${encodeURIComponent(parsed.songmid)}&encode=utf8`,
                    { method: 'get', headers: KUWO_HEADERS },
                );
                const text = await decodeKwLyric(response.raw);
                if (!text.trim()) return null;
                return normalizeLyricsDocument(parseLrcText(text), '');
            } catch {
                return null;
            }
        }
        default:
            throw fail(400, '插件不支持该接口：' + String(operation));
    }
}

/* 导入共享路径：/lx/import（脚本全文）与 /lx/importUrl（先下载再导入）共用。 */
/* 桌面端规则：解析头部、上限 20 个、导入后自动切为当前源。内容重复时不报错： */
/* 直接切到已有的那条并返回成功——用户重复粘贴同一地址（例如随包星海）时，  */
/* 界面应显示“已导入过”，而不是悄悄失败。                                   */
async function importScript(host, script) {
    if (typeof script !== 'string' || !script.trim()) throw fail(400, '缺少自定义源脚本内容');
    if (Buffer.byteLength(script, 'utf8') > MAX_SCRIPT_BYTES) {
        throw fail(400, '自定义源脚本过大（上限 9 MB）');
    }
    const info = parseScriptInfo(script);
    const sha256 = crypto.createHash('sha256').update(script).digest('hex');
    const stored = listStoredScripts(host);
    // 旧条目没有 sha256 字段时按文件内容比对。
    let duplicate = stored.find((entry) => entry.sha256 === sha256) || null;
    if (!duplicate) {
        for (const entry of stored) {
            if (entry.sha256) continue;
            try {
                const existing = fs.readFileSync(path.join(dataDir(host), entry.file), 'utf8');
                if (crypto.createHash('sha256').update(existing).digest('hex') === sha256) {
                    duplicate = entry;
                    break;
                }
            } catch (error) {
                // 读不到旧文件时跳过，不影响新导入。
            }
        }
    }
    if (duplicate) {
        const state = readState(host);
        state.activeId = duplicate.id;
        writeState(host, state);
        invalidateRuntime();
        const runtime = await loadRuntime(host);
        return {
            imported: { ...duplicate, hosts: extractScriptHosts(script) },
            alreadyImported: true,
            inited: !!runtime.sources,
            sources: runtime.sources,
            hosts: extractScriptHosts(script),
        };
    }
    if (stored.length >= MAX_SCRIPTS) throw fail(400, '自定义源最多导入 20 个，请先删除不用的');
    const id = scriptId();
    fs.mkdirSync(dataDir(host), { recursive: true });
    fs.writeFileSync(path.join(dataDir(host), id + '.js'), script, 'utf8');
    const state = readState(host);
    state.scripts = listStoredScripts(host).filter((entry) => entry.id !== id);
    state.scripts.unshift({ id, ...info, file: id + '.js', addedAt: Date.now(), sha256 });
    state.activeId = id;
    writeState(host, state);
    invalidateRuntime();
    const runtime = await loadRuntime(host);
    return {
        imported: { id, ...info, sha256, hosts: extractScriptHosts(script) },
        inited: !!runtime.sources,
        sources: runtime.sources,
        hosts: extractScriptHosts(script),
    };
}

async function dispatchRoute(route, params) {
    const host = this.host;
    // worker 有两种入口：前缀路由已剥掉 /lx（route='/status'），
    // /plugin/lx/route/... 则带完整路径（route='/lx/status'），两种都接受。
    let clean = String(route || '').replace(/\/+$/, '') || '/';
    if (clean.startsWith('/lx/')) clean = clean.slice(3);
    if (clean === '') clean = '/';
    if (clean === '/status') {
        const scripts = listStoredScripts(host);
        const state = readState(host);
        const runtime = await loadRuntime(host).catch((error) => ({ error: error.message }));
        const active = scripts.find((entry) => entry.id === state.activeId) || null;
        return {
            activeId: state.activeId,
            scripts: scripts.map((entry) => ({ ...entry, hosts: scriptHosts(host, entry) })),
            bundled: fs.existsSync(bundledScriptPath()),
            dataDir: dataDir(host),
            inited: !!(runtime && runtime.sources),
            sources: runtime && runtime.sources ? runtime.sources : null,
            scriptName: runtime && runtime.info ? runtime.info.name : null,
            scriptVersion: runtime && runtime.info ? runtime.info.version : null,
            updateAlert: runtime && runtime.updateAlert ? runtime.updateAlert : null,
            initError: runtime && runtime.error ? runtime.error : null,
            logs: runtime && runtime.logs ? runtime.logs.slice(-20) : [],
            // 诊断用：当前源的播放域名、播放白名单、最近一次解析、上限。
            hosts: scriptHosts(host, active),
            playbackHosts: playbackHosts(),
            lastResolve: sanitizedLastResolve(),
            maxScripts: MAX_SCRIPTS,
        };
    }
    if (clean === '/import') {
        const script = typeof params === 'string' ? params : params && params.script;
        return importScript(host, script);
    }
    if (clean === '/importUrl') {
        // 桌面端 UserApiOnlineImportModal 的做法：输入 http(s) 地址下载脚本再导入。
        // httpRequest 自带 5 次重定向跟随与 gzip/deflate/br 解压。
        const url = typeof params === 'string' ? params : params && params.url;
        if (typeof url !== 'string' || !/^https?:\/\//i.test(url.trim())) {
            throw fail(400, '请输入 http(s) 开头的 js 地址');
        }
        const response = await httpRequest(url.trim(), { method: 'get', timeout: 30000 });
        if (response.statusCode !== 200) throw fail(502, '下载失败：HTTP ' + response.statusCode);
        const script = typeof response.body === 'string'
            ? response.body
            : Buffer.from(response.raw || '').toString('utf8');
        const imported = await importScript(host, script);
        return { ...imported, url: url.trim() };
    }
    if (clean === '/activate') {
        const id = params && params.id;
        const scripts = listStoredScripts(host);
        if (!scripts.some((entry) => entry.id === id)) throw fail(404, '找不到该自定义源脚本');
        const state = readState(host);
        state.activeId = id;
        writeState(host, state);
        invalidateRuntime();
        const runtime = await loadRuntime(host);
        return {
            activeId: id, inited: !!runtime.sources, sources: runtime.sources,
            hosts: scriptHosts(host, scripts.find((entry) => entry.id === id)),
        };
    }
    if (clean === '/remove') {
        const id = params && params.id;
        const file = path.join(dataDir(host), String(id || '') + '.js');
        if (fs.existsSync(file)) fs.unlinkSync(file);
        const state = readState(host);
        state.scripts = state.scripts.filter((entry) => entry.id !== id);
        if (state.activeId === id) state.activeId = null;
        writeState(host, state);
        invalidateRuntime();
        const next = readState(host);
        const nextActive = listStoredScripts(host).find((entry) => entry.id === next.activeId) || null;
        return { removed: id, hosts: scriptHosts(host, nextActive) };
    }
    if (clean === '/resolve-track') {
        // 洛雪做默认解析器：播任何平台的歌都先走这里。
        // 有 kw songmid（lx 曲目）直接解析；否则按歌名+歌手在酷我里找最匹配
        // 的一首再解析。{ title, artist, album, duration, songmid, type }。
        // 无脚本时 requireRuntime 报 404，调用方回退平台自身。
        const runtime = await requireRuntime(host);
        const title = String((params && params.title) || '').trim();
        const artist = String((params && params.artist) || '').trim();
        const album = String((params && params.album) || '').trim();
        const durationMs = Number((params && params.duration) || 0) || 0;
        let songmid = String((params && params.songmid) || '').trim();
        const requestedQuality = qualityForRequest(params && params.type);
        const started = Date.now();
        let matched = null;
        try {
            if (!songmid) {
                if (!title) throw fail(400, '缺少曲目信息，无法匹配');
                matched = await matchKwTrack({ title, artist, album, durationMs });
                if (!matched) throw fail(404, '酷我未找到匹配歌曲');
                songmid = matched.songmid;
            }
            const quality = pickSupportedQuality(runtime, 'kw', requestedQuality);
            const musicInfo = {
                name: matched ? matched.title : title,
                singer: matched ? matched.artist : artist,
                albumName: matched ? matched.album : album,
                songmid, source: 'kw',
                interval: formatPlayTime(Math.round((matched ? matched.duration : durationMs) / 1000)),
                img: '',
            };
            const url = await runtime.request('kw', 'musicUrl', { type: quality, musicInfo });
            const host = hostOf(url);
            recordResolve({
                title, artist, source: 'kw', quality, requestedQuality, url, host,
                hostAllowed: hostAllowed(url), ok: true, error: '', ms: Date.now() - started,
                resolver: 'lx',
                matchedTitle: matched ? matched.title : '', matchedArtist: matched ? matched.artist : '',
                matchedSongmid: songmid, matchedDirect: !matched,
            });
            return {
                url,
                tier: QUALITY_TIER[quality] || 'hq',
                qualityId: quality,
                providerTier: quality,
                format: quality === 'flac' || quality === 'flac24bit' ? 'flac' : 'mp3',
                bitrate: QUALITY_BITRATE[quality] || 320,
                matched: matched
                    ? { title: matched.title, artist: matched.artist, album: matched.album, songmid, duration: matched.duration }
                    : null,
                resolver: 'lx',
            };
        } catch (error) {
            recordResolve({
                title, artist, source: 'kw', quality: requestedQuality, requestedQuality, url: '', host: '',
                hostAllowed: false, ok: false,
                error: error && error.message ? error.message : String(error), ms: Date.now() - started,
                resolver: 'lx',
                matchedTitle: matched ? matched.title : '', matchedArtist: matched ? matched.artist : '',
                matchedSongmid: songmid, matchedDirect: !matched,
            });
            throw error;
        }
    }
    if (clean === '/resolve') {
        // 供设置页/调试直接验证脚本解析：{ source, action, musicInfo, type }。
        const runtime = await requireRuntime(host);
        const source = (params && params.source) || 'kw';
        const action = (params && params.action) || 'musicUrl';
        const musicInfo = (params && params.musicInfo) || {};
        const requestedQuality = qualityForRequest(params && params.type);
        const started = Date.now();
        try {
            if (action === 'musicUrl') {
                const quality = pickSupportedQuality(runtime, source, requestedQuality);
                const url = await runtime.request(source, 'musicUrl', { type: quality, musicInfo });
                const host = hostOf(url);
                recordResolve({
                    title: musicInfo.name || '', artist: musicInfo.singer || '', source, quality, requestedQuality, url, host,
                    hostAllowed: hostAllowed(url), ok: true, error: '', ms: Date.now() - started,
                });
                return { url };
            }
            const value = await runtime.request(source, action, { musicInfo });
            recordResolve({
                title: musicInfo.name || '', artist: musicInfo.singer || '', source,
                quality: qualityForRequest(params && params.type), url: '', host: '', hostAllowed: false,
                ok: true, error: '', ms: Date.now() - started,
            });
            return value;
        } catch (error) {
            recordResolve({
                title: musicInfo.name || '', artist: musicInfo.singer || '', source,
                quality: requestedQuality, requestedQuality, url: '', host: '', hostAllowed: false,
                ok: false, error: error && error.message ? error.message : String(error),
                ms: Date.now() - started,
            });
            throw error;
        }
    }
    throw fail(404, '未知洛雪路由：' + clean);
}

function create(host, options) {
    void options;
    const api = {
        host,
        dispatchNative(operation, args) {
            if (!OPERATIONS[operation]) throw fail(400, '插件不支持该接口：' + String(operation));
            return dispatchNative.call(api, operation, args);
        },
        dispatchRoute(route, params) {
            return dispatchRoute.call(api, route, params);
        },
        capabilities() {
            return dispatchNative.call(api, 'capabilities', []);
        },
    };
    return api;
}

module.exports = { create };
// 仅供测试：不参与插件契约，Registry 只读 .create。
module.exports._test = { parseScriptInfo, kwTypesFromMinfo, decodeKwLyric, formatPlayTime, parseDurationToMs, kwMusicInfo, httpRequest, httpGetJson, LxScriptRuntime, extractScriptHosts, hostAllowed, MAX_SCRIPTS, normalizeForMatch, matchScore, matchAccepted, matchKwTrack };
