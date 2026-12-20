// functions/api/transcript.js
// Cloudflare Pages Function: AI Video Transcript Generator
// Tier 1: YouTube Instant Captions (0 AI cost, any length)
// Tier 2: Groq Whisper whisper-large-v3-turbo (universal fallback for IG, FB, TikTok, X, Reddit, Vimeo, SoundCloud, YT w/o captions)
// Action 'summarize': Groq Llama 3.3 70B / 3.1 8B instant summary & key points

import { onRequestPost as analyzePost } from './analyze.js';

const MAX_AUDIO_BYTES = 24 * 1024 * 1024; // 24 MB (Groq Whisper limit is 25 MB)
const MAX_AI_DURATION_SEC = 1200; // 20 min cap for Whisper AI
const MAX_SUMMARY_CHARS = 18000;
const TOKEN_MAX_SKEW_MS = 10 * 60 * 1000; // ±10 minutes
const CACHE_TTL_SECONDS = 86400; // 24 hours

// Per-IP tiered rate limiting stores
const generalLimits = new Map(); // 20 / 10 min
const aiShortLimits = new Map(); // 5 / 15 min
const aiDailyLimits = new Map(); // 20 / 24h
const summaryLimits = new Map(); // 8 / 15 min

function checkRateLimit(store, ip, maxCount, windowMs) {
  if (!ip || ip === 'unknown') return { limited: false, retryAfter: 0 };
  const now = Date.now();
  if (store.size > 3000) {
    for (const [k, v] of store.entries()) {
      if (v.expiresAt < now) store.delete(k);
    }
  }
  const rec = store.get(ip);
  if (!rec || rec.expiresAt < now) {
    store.set(ip, { count: 1, expiresAt: now + windowMs });
    return { limited: false, retryAfter: 0 };
  }
  if (rec.count >= maxCount) {
    return { limited: true, retryAfter: Math.max(1, Math.ceil((rec.expiresAt - now) / 1000)) };
  }
  rec.count += 1;
  return { limited: false, retryAfter: 0 };
}

const CORS_HEADERS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Methods': 'POST, OPTIONS',
  'Access-Control-Allow-Headers': 'Content-Type, X-HK-Client, X-User-Groq-Key',
  'Access-Control-Max-Age': '86400'
};

function jsonResponse(payload, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      ...CORS_HEADERS,
      ...extraHeaders
    }
  });
}

export async function onRequestOptions() {
  return new Response(null, { status: 204, headers: CORS_HEADERS });
}

function hkComputeChecksum(str) {
  let h = 2166136261;
  for (let i = 0; i < str.length; i++) {
    h ^= str.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return (h >>> 0).toString(36);
}

function isAllowedOrigin(request) {
  const raw = request.headers.get('Origin') || request.headers.get('Referer') || '';
  if (!raw) return false;
  try {
    const host = new URL(raw).hostname.toLowerCase();
    return (
      host === 'hkdownloader.online' ||
      host === 'www.hkdownloader.online' ||
      host === 'hk-downloader-pro.pages.dev' ||
      host.endsWith('.hk-downloader-pro.pages.dev') ||
      host === 'localhost' ||
      host === '127.0.0.1'
    );
  } catch {
    return false;
  }
}

function isValidClientToken(token, keySlice) {
  if (!token || typeof token !== 'string') return false;
  const parts = token.split(':');
  if (parts.length !== 3 || parts[0] !== 'v1') return false;
  const ts = Number(parts[1]);
  if (!Number.isFinite(ts) || Math.abs(Date.now() - ts) > TOKEN_MAX_SKEW_MS) return false;
  const expected = hkComputeChecksum(`${parts[1]}:${keySlice}:hk-tx-v1`);
  return parts[2] === expected;
}

function isSafePublicUrl(urlStr) {
  if (!urlStr || typeof urlStr !== 'string' || urlStr.length > 2048) return false;
  try {
    const parsed = new URL(urlStr);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return false;
    const host = parsed.hostname.toLowerCase();
    if (
      host === 'localhost' ||
      host === '127.0.0.1' ||
      host === '::1' ||
      host === '[::1]' ||
      host === '0.0.0.0' ||
      host === '169.254.169.254' ||
      host === 'metadata.google.internal' ||
      host.endsWith('.local') ||
      host.endsWith('.internal')
    ) {
      return false;
    }
    const ipv4 = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
    if (ipv4) {
      const oct = ipv4.slice(1).map(Number);
      if (oct.some(o => o > 255)) return false;
      const [o1, o2] = oct;
      if (o1 === 0 || o1 === 10 || o1 === 127) return false;
      if (o1 === 169 && o2 === 254) return false;
      if (o1 === 172 && o2 >= 16 && o2 <= 31) return false;
      if (o1 === 192 && o2 === 168) return false;
    }
    return true;
  } catch {
    return false;
  }
}

function extractYoutubeId(urlStr) {
  if (!urlStr) return null;
  const m = urlStr.match(/(?:youtube\.com\/(?:watch\?.*v=|shorts\/|embed\/|live\/)|youtu\.be\/)([a-zA-Z0-9_-]{11})/);
  return m ? m[1] : null;
}

function detectPlatform(urlStr) {
  const u = (urlStr || '').toLowerCase();
  if (u.includes('youtube.com') || u.includes('youtu.be')) return 'YouTube';
  if (u.includes('instagram.com')) return 'Instagram';
  if (u.includes('facebook.com') || u.includes('fb.watch')) return 'Facebook';
  if (u.includes('tiktok.com')) return 'TikTok';
  if (u.includes('twitter.com') || u.includes('x.com')) return 'Twitter / X';
  if (u.includes('reddit.com') || u.includes('redd.it')) return 'Reddit';
  if (u.includes('vimeo.com')) return 'Vimeo';
  if (u.includes('soundcloud.com')) return 'SoundCloud';
  if (u.includes('dailymotion.com') || u.includes('dai.ly')) return 'Dailymotion';
  if (u.includes('twitch.tv')) return 'Twitch';
  return 'Video';
}

function decodeHtmlEntities(text) {
  if (!text) return '';
  return text
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'")
    .replace(/&#x([0-9a-fA-F]+);/g, (_, hex) => String.fromCharCode(parseInt(hex, 16)))
    .replace(/&#(\d+);/g, (_, dec) => String.fromCharCode(parseInt(dec, 10)))
    .replace(/\u200b/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

function normalizeUrlForCache(rawUrl) {
  try {
    const ytId = extractYoutubeId(rawUrl);
    if (ytId) return `https://www.youtube.com/watch?v=${ytId}`;
    const u = new URL(rawUrl);
    u.hash = '';
    for (const k of ['si', 'igsh', 'igshid', 'fbclid', 'utm_source', 'utm_medium', 'utm_campaign', 'utm_content', 'utm_term', 't']) {
      u.searchParams.delete(k);
    }
    return u.toString();
  } catch {
    return rawUrl.trim();
  }
}

function makeCacheKey(normalizedUrl, language) {
  const safeLang = (language || 'auto').toLowerCase().replace(/[^a-z-]/g, '').slice(0, 12) || 'auto';
  return new Request(`https://cache.hkdownloader.online/transcript/v1?lang=${encodeURIComponent(safeLang)}&url=${encodeURIComponent(normalizedUrl)}`);
}

// ── TIER 1: YouTube Instant Captions via Innertube ──────────────────────────
async function fetchYoutubeCaptions(videoId, requestedLang = 'auto') {
  const clients = [
    {
      ua: 'com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip',
      clientNameId: '3',
      clientVersion: '20.10.38',
      context: {
        client: {
          clientName: 'ANDROID',
          clientVersion: '20.10.38',
          androidSdkVersion: 34,
          osName: 'Android',
          osVersion: '14',
          hl: 'en',
          gl: 'US'
        }
      }
    },
    {
      ua: 'com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)',
      clientNameId: '5',
      clientVersion: '20.03.02',
      context: {
        client: {
          clientName: 'IOS',
          clientVersion: '20.03.02',
          deviceMake: 'Apple',
          deviceModel: 'iPhone16,2',
          osName: 'iPhone',
          osVersion: '18.2.1.22C161',
          hl: 'en',
          gl: 'US'
        }
      }
    }
  ];

  let playerData = null;
  let lastError = null;

  for (const c of clients) {
    try {
      const resp = await fetch('https://www.youtube.com/youtubei/v1/player?prettyPrint=false', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'User-Agent': c.ua,
          'X-YouTube-Client-Name': c.clientNameId,
          'X-YouTube-Client-Version': c.clientVersion,
          'Accept-Language': 'en-US,en;q=0.9'
        },
        body: JSON.stringify({
          context: c.context,
          videoId,
          contentCheckOk: true,
          racyCheckOk: true
        }),
        signal: AbortSignal.timeout(7000)
      });
      if (!resp.ok) continue;
      const data = await resp.json();
      const tracks = data?.captions?.playerCaptionsTracklistRenderer?.captionTracks;
      if (Array.isArray(tracks) && tracks.length > 0) {
        playerData = data;
        break;
      }
      if (!playerData && data?.videoDetails?.title) {
        playerData = data;
      }
      const status = data?.playabilityStatus?.status;
      if (status && status !== 'OK') {
        lastError = data?.playabilityStatus?.reason || status;
      }
    } catch (e) {
      lastError = e?.message || String(e);
    }
  }

  const videoDetails = playerData?.videoDetails || {};
  const tracks = playerData?.captions?.playerCaptionsTracklistRenderer?.captionTracks || [];

  if (!tracks.length) {
    return { found: false, videoDetails, reason: lastError || 'No captions available' };
  }

  // Select best track
  const reqLang = (requestedLang || 'auto').toLowerCase();
  let chosen = null;

  if (reqLang !== 'auto') {
    chosen =
      tracks.find(t => (t.languageCode || '').toLowerCase() === reqLang && t.kind !== 'asr') ||
      tracks.find(t => (t.languageCode || '').toLowerCase() === reqLang) ||
      tracks.find(t => (t.languageCode || '').toLowerCase().startsWith(reqLang));
  }
  if (!chosen) {
    chosen =
      tracks.find(t => (t.languageCode || '').toLowerCase().startsWith('en') && t.kind !== 'asr') ||
      tracks.find(t => (t.languageCode || '').toLowerCase().startsWith('en')) ||
      tracks.find(t => t.kind !== 'asr') ||
      tracks[0];
  }

  const baseUrl = chosen.baseUrl;
  if (!baseUrl) {
    return { found: false, videoDetails, reason: 'Caption track missing URL' };
  }

  const segments = [];

  // Try json3 first
  try {
    const jUrl = baseUrl.includes('fmt=') ? baseUrl.replace(/fmt=[^&]+/, 'fmt=json3') : `${baseUrl}&fmt=json3`;
    const cResp = await fetch(jUrl, {
      headers: {
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36',
        'Accept-Language': 'en-US,en;q=0.9'
      },
      signal: AbortSignal.timeout(7000)
    });
    if (cResp.ok) {
      const text = await cResp.text();
      if (text.trim().startsWith('{')) {
        const j = JSON.parse(text);
        for (const ev of (j.events || [])) {
          if (!Array.isArray(ev.segs)) continue;
          const line = decodeHtmlEntities(ev.segs.map(s => s.utf8 || '').join(''));
          if (!line) continue;
          const start = Math.max(0, Number(ev.tStartMs || 0) / 1000);
          const dur = Math.max(0.5, Number(ev.dDurationMs || 2500) / 1000);
          segments.push({
            start: Number(start.toFixed(2)),
            end: Number((start + dur).toFixed(2)),
            text: line
          });
        }
      }
    }
  } catch {}

  // Fallback to XML caption track
  if (!segments.length) {
    try {
      const xUrl = baseUrl.replace(/&fmt=[^&]+/, '');
      const xResp = await fetch(xUrl, {
        headers: { 'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36' },
        signal: AbortSignal.timeout(7000)
      });
      if (xResp.ok) {
        const xml = await xResp.text();
        const tagRe = /<text\s+start="([^"]+)"(?:\s+dur="([^"]+)")?[^>]*>([\s\S]*?)<\/text>/g;
        let m;
        while ((m = tagRe.exec(xml)) !== null) {
          const line = decodeHtmlEntities(m[3].replace(/<[^>]+>/g, ' '));
          if (!line) continue;
          const start = Math.max(0, parseFloat(m[1]) || 0);
          const dur = Math.max(0.5, parseFloat(m[2]) || 2.5);
          segments.push({
            start: Number(start.toFixed(2)),
            end: Number((start + dur).toFixed(2)),
            text: line
          });
        }
      }
    } catch {}
  }

  if (!segments.length) {
    return { found: false, videoDetails, reason: 'Caption track was empty' };
  }

  const fullText = segments.map(s => s.text).join(' ').replace(/\s+/g, ' ').trim();
  const wordCount = fullText ? fullText.split(/\s+/).length : 0;
  const thumbs = videoDetails?.thumbnail?.thumbnails || [];
  const bestThumb = thumbs.length ? thumbs[thumbs.length - 1].url : `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg`;

  return {
    found: true,
    data: {
      title: videoDetails.title || `YouTube Video (${videoId})`,
      author: videoDetails.author || '',
      thumbnail: bestThumb,
      platform: 'YouTube',
      duration: Number(videoDetails.lengthSeconds || 0) || Math.ceil(segments[segments.length - 1]?.end || 0),
      language: chosen.languageCode || 'en',
      availableLanguages: tracks.slice(0, 15).map(t => ({
        code: t.languageCode,
        name: t.name?.simpleText || t.name?.runs?.[0]?.text || t.languageCode
      })),
      source: 'youtube-captions',
      segments,
      fullText,
      wordCount
    }
  };
}

// ── Streaming Byte-Limited Fetch (prevents OOM / huge file abuse) ───────────
async function fetchMediaWithLimit(mediaUrl, maxBytes) {
  const host = mediaUrl.toLowerCase();
  const headers = {
    'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36'
  };
  if (host.includes('tiktok') || host.includes('tikwm') || host.includes('byteoversea')) {
    headers['Referer'] = 'https://www.tiktok.com/';
  } else if (host.includes('instagram')) {
    headers['Referer'] = 'https://www.instagram.com/';
  } else if (host.includes('facebook') || host.includes('fbcdn')) {
    headers['Referer'] = 'https://www.facebook.com/';
  } else if (host.includes('twimg') || host.includes('twitter') || host.includes('x.com')) {
    headers['Referer'] = 'https://x.com/';
  } else if (host.includes('redd.it') || host.includes('reddit')) {
    headers['Referer'] = 'https://www.reddit.com/';
  } else if (host.includes('googlevideo') || host.includes('youtube')) {
    if (!host.includes('c=ios') && !host.includes('c=android')) {
      headers['Referer'] = 'https://www.youtube.com/';
    }
  }

  const resp = await fetch(mediaUrl, {
    headers,
    signal: AbortSignal.timeout(20000)
  });
  if (!resp.ok) {
    throw new Error(`Media download returned HTTP ${resp.status}`);
  }

  const lenHeader = parseInt(resp.headers.get('Content-Length') || '0', 10);
  if (lenHeader > maxBytes) {
    try { await resp.body?.cancel(); } catch {}
    const err = new Error('Audio/video file exceeds the 24 MB AI transcription limit.');
    err.status = 413;
    throw err;
  }

  const contentType = resp.headers.get('Content-Type') || 'audio/mp4';
  const reader = resp.body.getReader();
  const chunks = [];
  let total = 0;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > maxBytes) {
      try { await reader.cancel(); } catch {}
      const err = new Error('Audio/video file exceeds the 24 MB AI transcription limit.');
      err.status = 413;
      throw err;
    }
    chunks.push(value);
  }

  const merged = new Uint8Array(total);
  let offset = 0;
  for (const ch of chunks) {
    merged.set(ch, offset);
    offset += ch.byteLength;
  }

  return { bytes: merged, contentType, size: total };
}

function guessExtension(contentType, mediaUrl) {
  const ct = (contentType || '').toLowerCase();
  const u = (mediaUrl || '').toLowerCase();
  if (ct.includes('mpeg') || ct.includes('mp3') || u.includes('.mp3')) return 'mp3';
  if (ct.includes('wav') || u.includes('.wav')) return 'wav';
  if (ct.includes('ogg') || ct.includes('opus') || u.includes('.ogg')) return 'ogg';
  if (ct.includes('webm') || u.includes('.webm')) return 'webm';
  if (ct.includes('m4a') || ct.includes('mp4a') || u.includes('.m4a')) return 'm4a';
  if (ct.includes('mp4') || u.includes('.mp4')) return 'mp4';
  return 'm4a';
}

function pickBestAudioOrSmallestFormat(formats = []) {
  const valid = formats.filter(f => {
    const u = f?.directUrl || f?.url;
    return u && typeof u === 'string' && u.startsWith('http');
  });
  if (!valid.length) return null;

  // 1. Prefer audio-only streams (fastest & smallest)
  const audioOnly = valid.filter(f => {
    const q = `${f.quality || ''} ${f.label || ''} ${f.ext || ''} ${f.mimeType || ''}`.toLowerCase();
    return f.isAudioOnly || f.audioOnly || q.includes('mp3') || q.includes('m4a') || q.includes('audio');
  });
  if (audioOnly.length > 0) {
    return audioOnly[0];
  }

  // 2. Otherwise pick lowest-resolution progressive video (e.g. 360p / 480p mp4)
  const scoreRes = (f) => {
    const m = `${f.quality || ''} ${f.label || ''}`.match(/(\d{3,4})p/i);
    if (m) return parseInt(m[1], 10);
    if (f.height) return Number(f.height);
    return 720;
  };
  const sorted = [...valid].sort((a, b) => scoreRes(a) - scoreRes(b));
  return sorted[0];
}

// ── Action: Summarize with Groq Llama ───────────────────────────────────────
async function handleSummarize(body, groqKey, clientIp) {
  const sumLimit = checkRateLimit(summaryLimits, clientIp, 8, 15 * 60 * 1000);
  if (sumLimit.limited) {
    return jsonResponse(
      { error: `AI summary limit reached. Please wait ${sumLimit.retryAfter}s and try again.`, code: 'RATE_LIMITED' },
      429,
      { 'Retry-After': String(sumLimit.retryAfter) }
    );
  }

  if (!groqKey) {
    return jsonResponse(
      { error: 'Groq API key is not configured on the server. Paste your free Groq key in the optional key box to generate AI summaries.', code: 'GROQ_KEY_MISSING' },
      503
    );
  }

  const transcript = String(body.transcript || '').trim().slice(0, MAX_SUMMARY_CHARS);
  const title = String(body.title || 'Video').trim().slice(0, 200);
  if (transcript.length < 30) {
    return jsonResponse({ error: 'Transcript is too short to summarize.' }, 400);
  }

  const models = ['llama-3.3-70b-versatile', 'llama-3.1-8b-instant'];
  let lastErr = 'AI summary request failed';

  for (const model of models) {
    try {
      const resp = await fetch('https://api.groq.com/openai/v1/chat/completions', {
        method: 'POST',
        headers: {
          'Authorization': `Bearer ${groqKey}`,
          'Content-Type': 'application/json'
        },
        body: JSON.stringify({
          model,
          temperature: 0.3,
          max_tokens: 500,
          messages: [
            {
              role: 'system',
              content: 'You summarize video transcripts clearly and concisely. Return STRICT valid JSON only with keys: "summary" (2-3 crisp sentences) and "keyPoints" (array of 4-6 short, actionable bullet strings).'
            },
            {
              role: 'user',
              content: `Title: ${title}\n\nTranscript:\n${transcript}`
            }
          ]
        }),
        signal: AbortSignal.timeout(15000)
      });

      if (!resp.ok) {
        const errText = await resp.text().catch(() => '');
        lastErr = `Groq API HTTP ${resp.status}: ${errText.slice(0, 160)}`;
        continue;
      }

      const data = await resp.json();
      const raw = data?.choices?.[0]?.message?.content || '';
      let parsed = null;
      try {
        const cleaned = raw.replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/, '').trim();
        parsed = JSON.parse(cleaned);
      } catch {
        parsed = { summary: raw.trim(), keyPoints: [] };
      }
      return jsonResponse({
        summary: String(parsed.summary || '').trim(),
        keyPoints: Array.isArray(parsed.keyPoints) ? parsed.keyPoints.slice(0, 8).map(String) : [],
        model
      });
    } catch (e) {
      lastErr = e?.message || String(e);
    }
  }

  return jsonResponse({ error: lastErr }, 502);
}

// ── Main POST Handler ───────────────────────────────────────────────────────
export async function onRequestPost(context) {
  const { request, env } = context;
  const clientIp = request.headers.get('CF-Connecting-IP') || request.headers.get('x-real-ip') || 'unknown';

  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: 'Invalid JSON request body.' }, 400);
  }

  // 1. Honeypot check (bots fill hidden fields)
  if (body.website && String(body.website).trim() !== '') {
    return jsonResponse({ error: 'Request rejected.' }, 400);
  }

  const action = (body.action || 'transcribe').toLowerCase();
  const keySlice = action === 'summarize'
    ? String(body.title || 'summary').trim().slice(0, 32)
    : String(body.url || '').trim().slice(0, 32);

  // 2. Origin + Anti-bot X-HK-Client token verification
  if (!isAllowedOrigin(request) || !isValidClientToken(request.headers.get('X-HK-Client'), keySlice)) {
    return jsonResponse({ error: 'Unauthorized request origin or missing client token.', code: 'FORBIDDEN' }, 403);
  }

  // 3. Optional user BYOK Groq API key (never logged)
  const userGroqKey = (request.headers.get('X-User-Groq-Key') || '').trim();
  const groqKey = userGroqKey || env?.GROQ_API_KEY || '';

  if (action === 'summarize') {
    return handleSummarize(body, groqKey, clientIp);
  }

  // 4. General per-IP rate limit
  const genLimit = checkRateLimit(generalLimits, clientIp, 20, 10 * 60 * 1000);
  if (genLimit.limited) {
    return jsonResponse(
      { error: `Too many requests. Please wait ${genLimit.retryAfter}s before transcribing again.`, code: 'RATE_LIMITED' },
      429,
      { 'Retry-After': String(genLimit.retryAfter) }
    );
  }

  // 5. Strict URL & SSRF validation
  const rawUrl = String(body.url || '').trim();
  const language = String(body.language || 'auto').trim().toLowerCase().slice(0, 12) || 'auto';
  if (!isSafePublicUrl(rawUrl)) {
    return jsonResponse({ error: 'Please paste a valid public video URL (YouTube, Instagram, Facebook, TikTok, X, Reddit, Vimeo, SoundCloud).' }, 400);
  }

  // 6. Cloudflare Edge Cache (repeat viral videos cost 0 Groq quota)
  const normalizedUrl = normalizeUrlForCache(rawUrl);
  const cacheKey = makeCacheKey(normalizedUrl, language);
  const edgeCache = typeof caches !== 'undefined' && caches.default ? caches.default : null;

  if (edgeCache) {
    try {
      const hit = await edgeCache.match(cacheKey);
      if (hit) {
        const cachedPayload = await hit.json();
        return jsonResponse({ ...cachedPayload, cached: true }, 200, { 'X-HK-Cache': 'HIT' });
      }
    } catch {}
  }

  const platform = detectPlatform(rawUrl);
  const ytId = extractYoutubeId(rawUrl);

  // ── TIER 1: YouTube Instant Captions (Free, Unlimited, Any Length) ────────
  if (ytId) {
    const capRes = await fetchYoutubeCaptions(ytId, language);
    if (capRes.found && capRes.data) {
      const responseObj = capRes.data;
      if (edgeCache) {
        try {
          context.waitUntil(
            edgeCache.put(
              cacheKey,
              new Response(JSON.stringify(responseObj), {
                headers: {
                  'Content-Type': 'application/json; charset=utf-8',
                  'Cache-Control': `public, max-age=${CACHE_TTL_SECONDS}`
                }
              })
            )
          );
        } catch {}
      }
      return jsonResponse({ ...responseObj, cached: false }, 200, { 'X-HK-Cache': 'MISS' });
    }
  }

  // ── TIER 2: Universal Groq Whisper AI (whisper-large-v3-turbo) ────────────
  if (!groqKey) {
    return jsonResponse(
      {
        error: ytId
          ? 'No instant captions found for this YouTube video. Add a free Groq API key below (or ask the site admin to set GROQ_API_KEY) to transcribe with Whisper AI.'
          : `${platform} videos require Whisper AI transcription. Add a free Groq API key below (or set GROQ_API_KEY on the server) to transcribe instantly.`,
        code: 'GROQ_KEY_MISSING',
        platform
      },
      503
    );
  }

  // Enforce strict AI rate limits (only when using server key; BYOK skips server quota caps)
  if (!userGroqKey) {
    const shortAi = checkRateLimit(aiShortLimits, clientIp, 5, 15 * 60 * 1000);
    if (shortAi.limited) {
      return jsonResponse(
        { error: `AI transcription cooldown active (5 videos / 15 min). Try again in ${shortAi.retryAfter}s, or use your own free Groq API key.`, code: 'RATE_LIMITED' },
        429,
        { 'Retry-After': String(shortAi.retryAfter) }
      );
    }
    const dailyAi = checkRateLimit(aiDailyLimits, clientIp, 20, 24 * 60 * 60 * 1000);
    if (dailyAi.limited) {
      return jsonResponse(
        { error: `Daily AI transcription limit reached (20 videos / 24h). Try again later, or use your own free Groq API key.`, code: 'RATE_LIMITED' },
        429,
        { 'Retry-After': String(dailyAi.retryAfter) }
      );
    }
  }

  // Resolve media URL internally via existing analyze.js function
  let analyzeData;
  try {
    const internalReq = new Request(new URL('/api/analyze', request.url), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ inputUrl: rawUrl })
    });
    const analyzeResp = await analyzePost({ request: internalReq, env });
    analyzeData = await analyzeResp.json();
    if (!analyzeResp.ok || !analyzeData?.formats?.length) {
      return jsonResponse(
        { error: analyzeData?.error || `Could not extract audio/video stream from ${platform}. Please check the link is public.` },
        422
      );
    }
  } catch (e) {
    return jsonResponse({ error: `Media analyzer failed: ${e?.message || 'Unknown error'}` }, 502);
  }

  const durationSec = Number(analyzeData.duration || 0);
  if (durationSec > MAX_AI_DURATION_SEC) {
    return jsonResponse(
      { error: `This video is ${Math.round(durationSec / 60)} minutes long. AI transcription supports videos up to 20 minutes (longer YouTube videos with captions work with no limit).` },
      413
    );
  }

  const chosenFormat = pickBestAudioOrSmallestFormat(analyzeData.formats);
  const mediaUrl = chosenFormat?.directUrl || chosenFormat?.url;
  if (!mediaUrl || !isSafePublicUrl(mediaUrl)) {
    return jsonResponse({ error: `No downloadable audio/video stream found for this ${platform} link.` }, 422);
  }

  // Download media with strict 24 MB streaming cap
  let media;
  try {
    media = await fetchMediaWithLimit(mediaUrl, MAX_AUDIO_BYTES);
  } catch (e) {
    return jsonResponse({ error: e?.message || 'Failed to download audio stream for transcription.' }, e?.status || 502);
  }

  const ext = guessExtension(media.contentType, mediaUrl);
  const fileName = `audio.${ext}`;
  const form = new FormData();
  form.append('file', new Blob([media.bytes], { type: media.contentType || `audio/${ext}` }), fileName);
  form.append('model', 'whisper-large-v3-turbo');
  form.append('response_format', 'verbose_json');
  form.append('temperature', '0');
  if (language && language !== 'auto') {
    form.append('language', language.split('-')[0]);
  }

  let groqData;
  try {
    const gResp = await fetch('https://api.groq.com/openai/v1/audio/transcriptions', {
      method: 'POST',
      headers: { 'Authorization': `Bearer ${groqKey}` },
      body: form,
      signal: AbortSignal.timeout(45000)
    });
    if (!gResp.ok) {
      const errBody = await gResp.text().catch(() => '');
      return jsonResponse(
        { error: `Groq Whisper returned HTTP ${gResp.status}: ${errBody.slice(0, 180)}` },
        gResp.status === 401 ? 401 : 502
      );
    }
    groqData = await gResp.json();
  } catch (e) {
    return jsonResponse({ error: `Whisper AI request failed: ${e?.message || 'Timeout or network error'}` }, 502);
  }

  const segments = Array.isArray(groqData?.segments) && groqData.segments.length > 0
    ? groqData.segments
        .map(s => ({
          start: Number((Number(s.start || 0)).toFixed(2)),
          end: Number((Number(s.end || s.start || 0)).toFixed(2)),
          text: String(s.text || '').trim()
        }))
        .filter(s => s.text)
    : (groqData?.text ? [{ start: 0, end: durationSec || 5, text: String(groqData.text).trim() }] : []);

  if (!segments.length) {
    return jsonResponse({ error: 'No spoken speech was detected in this video.' }, 422);
  }

  const fullText = (groqData?.text || segments.map(s => s.text).join(' ')).replace(/\s+/g, ' ').trim();
  const responseObj = {
    title: analyzeData.title || `${platform} Video`,
    author: analyzeData.author || '',
    thumbnail: analyzeData.thumbnail || '',
    platform,
    duration: Number(groqData?.duration || durationSec || segments[segments.length - 1]?.end || 0),
    language: groqData?.language || language || 'auto',
    source: 'groq-whisper',
    segments,
    fullText,
    wordCount: fullText ? fullText.split(/\s+/).length : 0
  };

  if (edgeCache && !userGroqKey) {
    try {
      context.waitUntil(
        edgeCache.put(
          cacheKey,
          new Response(JSON.stringify(responseObj), {
            headers: {
              'Content-Type': 'application/json; charset=utf-8',
              'Cache-Control': `public, max-age=${CACHE_TTL_SECONDS}`
            }
          })
        )
      );
    } catch {}
  }

  return jsonResponse({ ...responseObj, cached: false }, 200, { 'X-HK-Cache': 'MISS' });
}
