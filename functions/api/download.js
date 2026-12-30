// functions/api/download.js
// Cloudflare Pages Function that proxies video/audio streams with proper CORS headers
// so browser fetch() and streaming downloads never fail with CORS or network errors.

// Rate limiting maps: client IP -> { count, expiresAt }
const RATE_LIMIT_WINDOW_MS = 5 * 60 * 1000; // 5 minutes
const MAX_DOWNLOADS_PER_WINDOW = 25; // max 25 new downloads per 5 minutes per IP
const MAX_CHUNKS_PER_WINDOW = 800; // max 800 continuation Range chunks per 5 minutes per IP
const downloadIpCounts = new Map();
const chunkIpCounts = new Map();

function checkIpLimit(store, ip, maxCount) {
  if (!ip || ip === 'unknown') return false;
  const now = Date.now();
  if (store.size > 2000) {
    for (const [key, val] of store.entries()) {
      if (val.expiresAt < now) store.delete(key);
    }
  }
  const record = store.get(ip);
  if (!record || record.expiresAt < now) {
    store.set(ip, { count: 1, expiresAt: now + RATE_LIMIT_WINDOW_MS });
    return false;
  }
  record.count += 1;
  return record.count > maxCount;
}

function isDownloadRateLimited(ip, isContinuationChunk = false) {
  if (isContinuationChunk) {
    return checkIpLimit(chunkIpCounts, ip, MAX_CHUNKS_PER_WINDOW);
  }
  return checkIpLimit(downloadIpCounts, ip, MAX_DOWNLOADS_PER_WINDOW);
}

export async function onRequestOptions() {
  return new Response(null, {
    status: 204,
    headers: {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'GET, HEAD, OPTIONS',
      'Access-Control-Allow-Headers': '*',
      'Access-Control-Max-Age': '86400'
    }
  });
}

export async function onRequestHead(context) {
  return onRequestGet(context);
}

function isSafePublicUrl(urlStr) {
  try {
    const parsed = new URL(urlStr);
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return false;
    const host = parsed.hostname.toLowerCase();
    if (
      host === 'localhost' ||
      host === '127.0.0.1' ||
      host === '::1' ||
      host === '0.0.0.0' ||
      host === '169.254.169.254' ||
      host === 'metadata.google.internal' ||
      host.endsWith('.local') ||
      host.endsWith('.internal')
    ) {
      return false;
    }
    // Block private IPv4 ranges: 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 127.0.0.0/8, 169.254.0.0/16
    const ipv4Match = host.match(/^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/);
    if (ipv4Match) {
      const octets = ipv4Match.slice(1).map(Number);
      if (octets.some(o => o > 255)) return false;
      const [o1, o2] = octets;
      if (o1 === 10) return false;
      if (o1 === 127) return false;
      if (o1 === 169 && o2 === 254) return false;
      if (o1 === 172 && (o2 >= 16 && o2 <= 31)) return false;
      if (o1 === 192 && o2 === 168) return false;
      if (o1 === 0) return false;
    }
    return true;
  } catch (e) {
    return false;
  }
}

async function fetchYoutubeWatchSession(vidId) {
  const cookiePairs = ['PREF=hl=en&tz=UTC', 'SOCS=CAI'];
  let visitorData = '';
  let sts = 20746;
  try {
    const embedRes = await fetch(`https://www.youtube.com/embed/${vidId}`, {
      headers: {
        'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36',
        'Accept-Language': 'en-US,en;q=0.9',
        'Cookie': 'PREF=hl=en&tz=UTC; SOCS=CAI'
      },
      signal: AbortSignal.timeout(3500)
    });
    const setCookies = typeof embedRes.headers.getSetCookie === 'function' ? embedRes.headers.getSetCookie() : [];
    for (const sc of setCookies) {
      const pair = sc.split(';')[0]?.trim();
      if (pair) cookiePairs.push(pair);
    }
    const eHtml = await embedRes.text();
    const vm = eHtml.match(/"VISITOR_DATA"\s*:\s*"([^"]+)"/) || eHtml.match(/"visitorData"\s*:\s*"([^"]+)"/);
    if (vm) visitorData = vm[1];
    const sm = eHtml.match(/"STS"\s*:\s*(\d+)/);
    if (sm) sts = parseInt(sm[1], 10);
  } catch (e) {}

  if (!visitorData) {
    try {
      const watchRes = await fetch(`https://www.youtube.com/watch?v=${vidId}&bpctr=9999999999&has_verified=1`, {
        headers: {
          'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36',
          'Accept-Language': 'en-US,en;q=0.9',
          'Cookie': 'PREF=hl=en&tz=UTC; SOCS=CAI'
        },
        signal: AbortSignal.timeout(4000)
      });
      const setCookies = typeof watchRes.headers.getSetCookie === 'function' ? watchRes.headers.getSetCookie() : [];
      for (const sc of setCookies) {
        const pair = sc.split(';')[0]?.trim();
        if (pair) cookiePairs.push(pair);
      }
      const html = await watchRes.text();
      const vm = html.match(/"VISITOR_DATA"\s*:\s*"([^"]+)"/) || html.match(/"visitorData"\s*:\s*"([^"]+)"/);
      if (vm) visitorData = vm[1];
      const sm = html.match(/"STS"\s*:\s*(\d+)/);
      if (sm) sts = parseInt(sm[1], 10);
    } catch (e) {}
  }
  return { visitorData, cookieHeader: [...new Set(cookiePairs)].join('; '), sts };
}

async function resolveYoutubeFreshStream(videoId, targetItag = null, targetQuality = null) {
  const visionUa = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15';

  const clients = [
    {
      name: 'ANDROID',
      version: '20.10.38',
      clientNameId: '3',
      ua: 'com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip',
      isNative: true,
      context: {
        clientName: 'ANDROID',
        clientVersion: '20.10.38',
        androidSdkVersion: 34,
        osName: 'Android',
        osVersion: '14',
        gl: 'US',
        hl: 'en'
      }
    },
    {
      name: 'IOS',
      version: '20.03.02',
      clientNameId: '5',
      ua: 'com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)',
      isNative: true,
      context: {
        clientName: 'IOS',
        clientVersion: '20.03.02',
        deviceMake: 'Apple',
        deviceModel: 'iPhone16,2',
        osName: 'iPhone',
        osVersion: '18.2.1.22C161',
        gl: 'US',
        hl: 'en'
      }
    },
    {
      name: 'VISIONOS',
      version: '1.02',
      clientNameId: '101',
      ua: visionUa,
      isNative: false,
      context: {
        clientName: 'VISIONOS',
        clientVersion: '1.02',
        deviceMake: 'Apple',
        deviceModel: 'RealityDevice17,1',
        userAgent: visionUa,
        osName: 'visionOS',
        osVersion: '26.5.23O471',
        hl: 'en',
        timeZone: 'UTC',
        utcOffsetMinutes: 0
      }
    }
  ];

  const lazySession = await fetchYoutubeWatchSession(videoId);

  for (const c of clients) {
    try {
      const headers = {
        'Content-Type': 'application/json',
        'X-YouTube-Client-Name': c.clientNameId,
        'X-YouTube-Client-Version': c.version,
        'User-Agent': c.ua,
        'Accept': '*/*',
        'Accept-Language': 'en-US,en;q=0.9'
      };

      const clientContext = { ...c.context };
      if (lazySession?.visitorData) {
        clientContext.visitorData = lazySession.visitorData;
        headers['X-Goog-Visitor-Id'] = lazySession.visitorData;
      }

      const payload = {
        videoId: videoId,
        context: { client: clientContext },
        contentCheckOk: true,
        racyCheckOk: true
      };

      if (lazySession?.sts) {
        payload.playbackContext = {
          contentPlaybackContext: {
            html5Preference: 'HTML5_PREF_WANTS',
            signatureTimestamp: lazySession.sts
          }
        };
      }

      if (!c.isNative) {
        headers['Origin'] = 'https://www.youtube.com';
        if (lazySession?.cookieHeader) headers['Cookie'] = lazySession.cookieHeader;
      }

      const resp = await fetch('https://www.youtube.com/youtubei/v1/player?prettyPrint=false', {
        method: 'POST',
        headers,
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(5000)
      });
      if (!resp.ok) continue;
      const data = await resp.json();
      const rawFormats = data?.streamingData?.formats || [];
      const adaptive = data?.streamingData?.adaptiveFormats || [];

      // Always have progressive stream (itag 18 / 22) ready as guaranteed-working fallback
      const progressiveStream = rawFormats.find(f => f.url);

      // 1. If exact itag requested, match it first
      if (targetItag) {
        const itagNum = parseInt(targetItag, 10);
        for (const f of rawFormats) {
          if (f.itag === itagNum && f.url) return f.url;
        }
        for (const af of adaptive) {
          if (af.itag === itagNum && af.url) return af.url;
        }
      }

      // 2. If targetQuality is audio, pick best audio stream (or progressive stream as fallback)
      const qStr = String(targetQuality || '').toLowerCase();
      if (qStr === 'audio' || qStr.includes('mp3') || qStr.includes('m4a')) {
        const audioOnly = adaptive.filter(af => (af.mimeType || '').startsWith('audio/') && af.url);
        audioOnly.sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0));
        if (audioOnly.length > 0 && !c.isNative) return audioOnly[0].url;
        if (progressiveStream) return progressiveStream.url;
        if (audioOnly.length > 0) return audioOnly[0].url;
      }

      // 3. If targetQuality specifies a height (e.g. 1080, 720, 480, 360)
      const qHeightMatch = qStr.match(/\d{3,4}/);
      const targetHeight = qHeightMatch ? parseInt(qHeightMatch[0], 10) : null;
      if (targetHeight) {
        // For 720p or 360p, prefer progressive muxed stream if available
        for (const f of rawFormats) {
          if (f.url && f.height === targetHeight) return f.url;
        }
        const matchingVideos = adaptive.filter(af => af.url && af.height === targetHeight);
        if (matchingVideos.length > 0) {
          matchingVideos.sort((a, b) => {
            const aIsAvc = (a.mimeType || '').includes('avc1') ? 1 : 0;
            const bIsAvc = (b.mimeType || '').includes('avc1') ? 1 : 0;
            if (bIsAvc !== aIsAvc) return bIsAvc - aIsAvc;
            return (b.bitrate || 0) - (a.bitrate || 0);
          });
          return matchingVideos[0].url;
        }
      }

      // 4. Default: Progressive stream if available (reliable, no 403, contains audio)
      if (progressiveStream) return progressiveStream.url;

      // 5. Fallback: Highest resolution adaptive video stream
      const videoAdaptive = adaptive.filter(af => af.url && af.height);
      if (videoAdaptive.length > 0) {
        videoAdaptive.sort((a, b) => (b.height || 0) - (a.height || 0));
        return videoAdaptive[0].url;
      }
    } catch (e) {}
  }
  return null;
}

export async function onRequestGet(context) {
  const { request } = context;

  // Enforce IP Rate Limiting (separate higher quota for continuation Range chunks N > 0)
  const clientIp = request.headers.get('CF-Connecting-IP') || request.headers.get('x-real-ip') || 'unknown';
  const incomingRange = request.headers.get('Range') || '';
  const contMatch = incomingRange.trim().match(/^bytes=(\d+)-/i);
  const isContinuationChunk = Boolean(contMatch && parseInt(contMatch[1], 10) > 0);
  if (isDownloadRateLimited(clientIp, isContinuationChunk)) {
    return new Response(JSON.stringify({
      error: 'Fair-use download limit exceeded (max 25 requests / 5 min). Please wait a few minutes before starting more downloads.',
      code: 'RATE_LIMITED'
    }), {
      status: 429,
      headers: {
        'Content-Type': 'application/json',
        'Retry-After': '300',
        'Access-Control-Allow-Origin': '*'
      }
    });
  }

  const urlObj = new URL(request.url);
  let targetUrl = urlObj.searchParams.get('url') || urlObj.searchParams.get('token');
  const filename = urlObj.searchParams.get('filename') || 'video.mp4';
  const type = urlObj.searchParams.get('type') || '';
  const ytId = urlObj.searchParams.get('id') || urlObj.searchParams.get('ytId') || urlObj.searchParams.get('videoId');

  let resolvedYtId = ytId;
  if (!resolvedYtId && targetUrl) {
    const m = targetUrl.match(/(?:v=|youtu\.be\/|shorts\/|embed\/)([a-zA-Z0-9_-]{11})/);
    if (m) resolvedYtId = m[1];
  }
  const targetItag = targetUrl ? (targetUrl.match(/[?&]itag=(\d+)/)?.[1] || null) : null;
  const targetQuality = urlObj.searchParams.get('quality') || '';

  // If no direct targetUrl provided, resolve freshly on this Cloudflare node
  if ((!targetUrl || !targetUrl.startsWith('http')) && resolvedYtId) {
    try {
      const freshUrl = await resolveYoutubeFreshStream(resolvedYtId, targetItag, targetQuality);
      if (freshUrl) {
        targetUrl = freshUrl;
      }
    } catch (e) {}
  }

  if (!targetUrl || !isSafePublicUrl(targetUrl)) {
    return new Response(JSON.stringify({ error: 'Target URL is missing, invalid, or points to an unauthorized network address' }), {
      status: 400,
      headers: { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' }
    });
  }

  try {
    let referer = '';
    if (targetUrl.includes('googlevideo') || targetUrl.includes('youtube')) {
      if (!targetUrl.includes('c=IOS') && !targetUrl.includes('c=ANDROID')) {
        referer = 'https://www.youtube.com/';
      }
    } else if (targetUrl.includes('tiktok') || targetUrl.includes('tiktokcdn') || targetUrl.includes('byteoversea') || targetUrl.includes('ibytedtos') || targetUrl.includes('tikwm')) {
      referer = 'https://www.tiktok.com/';
    } else if (targetUrl.includes('instagram')) {
      referer = 'https://www.instagram.com/';
    } else if (targetUrl.includes('facebook') || targetUrl.includes('fbcdn')) {
      referer = 'https://www.facebook.com/';
    } else if (targetUrl.includes('twimg') || targetUrl.includes('twitter') || targetUrl.includes('x.com')) {
      referer = 'https://x.com/';
    } else if (targetUrl.includes('rapidsave')) {
      referer = 'https://rapidsave.com/';
    } else if (targetUrl.includes('redd.it') || targetUrl.includes('reddit')) {
      referer = 'https://www.reddit.com/';
    } else if (targetUrl.includes('pinimg') || targetUrl.includes('pinterest')) {
      referer = 'https://www.pinterest.com/';
    }

    const isYt = targetUrl.includes('googlevideo') || targetUrl.includes('youtube');
    const ytAndroidUa = 'com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip';
    const ytIosUa = 'com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)';
    const ytSafariUa = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15';
    const chromeUa = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Safari/537.36';
    let uasToTry = [chromeUa];
    if (isYt) {
      if (targetUrl.includes('c=ANDROID')) {
        uasToTry = [ytAndroidUa, ytIosUa, ytSafariUa, chromeUa];
      } else if (targetUrl.includes('c=IOS')) {
        uasToTry = [ytIosUa, ytAndroidUa, ytSafariUa, chromeUa];
      } else {
        uasToTry = [ytSafariUa, ytAndroidUa, ytIosUa, chromeUa];
      }
    }

    const rangeHeader = request.headers.get('Range');
    const hasBoundedRange = Boolean(rangeHeader && /^bytes=\d+-\d+$/i.test(rangeHeader.trim()));
    const CHUNK_BYTES = 512 * 1024; // 512 KB bounded chunks stay under Cloudflare timeout on throttled YT videos
    const useChunkedYt = isYt && !hasBoundedRange;
    const effectiveRange = useChunkedYt ? `bytes=0-${CHUNK_BYTES - 1}` : rangeHeader;
    let winningUa = uasToTry[0];
    let upstream = null;

    for (const ua of uasToTry) {
      const upstreamHeaders = { 'User-Agent': ua };
      if (referer) upstreamHeaders['Referer'] = referer;
      if (effectiveRange) upstreamHeaders['Range'] = effectiveRange;

      try {
        upstream = await fetch(targetUrl, {
          headers: upstreamHeaders
        });
        if (upstream.ok || upstream.status === 206) {
          winningUa = ua;
          break;
        }
        try { await upstream.body?.cancel(); } catch (e) {}
      } catch (e) {}
    }

    // If TikTok stream returned 403/502 (e.g. cookie-bound webapp-prime URL), re-resolve via tikwm using pageUrl
    const pageUrlParam = urlObj.searchParams.get('pageUrl') || '';
    if ((!upstream || (!upstream.ok && upstream.status !== 206)) && pageUrlParam && pageUrlParam.includes('tiktok.com')) {
      try {
        const twResp = await fetch(`https://www.tikwm.com/api/?url=${encodeURIComponent(pageUrlParam)}&hd=1`, {
          headers: {
            'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36',
            'Accept': 'application/json',
            'Referer': 'https://www.tikwm.com/'
          },
          signal: AbortSignal.timeout(5000)
        });
        if (twResp.ok) {
          const twData = await twResp.json();
          const freshTtUrl = twData?.data?.hdplay || twData?.data?.play || twData?.data?.wmplay;
          if (freshTtUrl) {
            const fullFresh = freshTtUrl.startsWith('http') ? freshTtUrl : `https://www.tikwm.com${freshTtUrl.startsWith('/') ? '' : '/'}${freshTtUrl}`;
            const ttHeaders = { 'User-Agent': uasToTry[0], 'Referer': 'https://www.tiktok.com/' };
            if (rangeHeader) ttHeaders['Range'] = rangeHeader;
            upstream = await fetch(fullFresh, { headers: ttHeaders });
          }
        }
      } catch (e) {}
    }

    // If googlevideo returned 403 due to IP mismatch, attempt on-demand re-resolution
    if ((!upstream || upstream.status === 403) && resolvedYtId) {
      let freshUrl = await resolveYoutubeFreshStream(resolvedYtId, targetItag, targetQuality);
      if (freshUrl) {
        targetUrl = freshUrl;
        for (const ua of uasToTry) {
          const upstreamHeaders = { 'User-Agent': ua };
          if (referer) upstreamHeaders['Referer'] = referer;
          if (effectiveRange) upstreamHeaders['Range'] = effectiveRange;
          try {
            upstream = await fetch(targetUrl, { headers: upstreamHeaders });
            if (upstream.ok || upstream.status === 206) {
              winningUa = ua;
              break;
            }
            try { await upstream.body?.cancel(); } catch (e) {}
          } catch (e) {}
        }
      }

      // If still 403, fall back to guaranteed progressive format (itag 18 / 22)
      if ((!upstream || upstream.status === 403) && resolvedYtId) {
        const progUrl = await resolveYoutubeFreshStream(resolvedYtId, '18');
        if (progUrl && progUrl !== targetUrl) {
          targetUrl = progUrl;
          for (const ua of uasToTry) {
            const upstreamHeaders = { 'User-Agent': ua };
            if (referer) upstreamHeaders['Referer'] = referer;
            if (effectiveRange) upstreamHeaders['Range'] = effectiveRange;
            try {
              upstream = await fetch(targetUrl, { headers: upstreamHeaders });
              if (upstream.ok || upstream.status === 206) {
                winningUa = ua;
                break;
              }
              try { await upstream.body?.cancel(); } catch (e) {}
            } catch (e) {}
          }
        }
      }

      // If still failing, query Vercel yt-dlp backend for fresh stream URL
      if ((!upstream || (!upstream.ok && upstream.status !== 206)) && resolvedYtId) {
        try {
          const ytdlpUrl = (context.env?.YTDLP_API_URL || 'https://hk-downloader-pro.vercel.app').replace(/\/+$/, '');
          const analyzeReq = await fetch(`${ytdlpUrl}/api/analyze`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
              inputUrl: `https://www.youtube.com/watch?v=${resolvedYtId}`,
              preset: { videoQuality: targetQuality || '720' }
            }),
            signal: AbortSignal.timeout(8500)
          });
          if (analyzeReq.ok) {
            const data = await analyzeReq.json();
            const chosenFormat = (data.formats || []).find(f => f.directUrl && !f.isAudio) || (data.formats || [])[0];
            if (chosenFormat && chosenFormat.directUrl && chosenFormat.directUrl !== targetUrl) {
              targetUrl = chosenFormat.directUrl;
              for (const ua of uasToTry) {
                const upstreamHeaders = { 'User-Agent': ua };
                if (referer) upstreamHeaders['Referer'] = referer;
                if (effectiveRange) upstreamHeaders['Range'] = effectiveRange;
                try {
                  upstream = await fetch(targetUrl, { headers: upstreamHeaders });
                  if (upstream.ok || upstream.status === 206) {
                    winningUa = ua;
                    break;
                  }
                  try { await upstream.body?.cancel(); } catch (e) {}
                } catch (e) {}
              }
            }
          }
        } catch (e) {}
      }
    }

    if (!upstream || (!upstream.ok && upstream.status !== 206)) {
      return new Response(JSON.stringify({ error: `Upstream returned status ${upstream ? upstream.status : 'timeout'}` }), {
        status: 502,
        headers: { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' }
      });
    }

    const headers = new Headers();
    const contentType = upstream.headers.get('content-type') || 'application/octet-stream';
    const contentLength = upstream.headers.get('content-length');
    const contentRange = upstream.headers.get('content-range');
    const acceptRanges = upstream.headers.get('accept-ranges');

    headers.set('Content-Type', contentType);
    headers.set('Access-Control-Allow-Origin', '*');
    headers.set('Access-Control-Allow-Methods', 'GET, HEAD, OPTIONS');
    headers.set('Access-Control-Expose-Headers', 'Content-Length, Content-Range, Content-Type, Accept-Ranges');
    headers.set('Content-Disposition', `attachment; filename="${encodeURIComponent(filename)}"`);
    headers.set('Cache-Control', 'public, max-age=3600');

    // Transparently stitch bounded 4 MB Range chunks into a single HTTP 200 stream for YouTube
    if (useChunkedYt && upstream.status === 206 && contentRange) {
      const crMatch = contentRange.match(/bytes\s+\d+-(\d+)\/(\d+)/i);
      if (crMatch) {
        const firstEnd = parseInt(crMatch[1], 10);
        const totalBytes = parseInt(crMatch[2], 10);
        headers.set('Content-Length', String(totalBytes));
        headers.set('Accept-Ranges', 'bytes');

        if (totalBytes <= firstEnd + 1) {
          return new Response(upstream.body, { status: 200, headers });
        }

        let currentReader = upstream.body.getReader();
        let nextOffset = firstEnd + 1;
        const stream = new ReadableStream({
          async pull(controller) {
            try {
              while (true) {
                if (currentReader) {
                  const { done, value } = await currentReader.read();
                  if (!done) {
                    controller.enqueue(value);
                    return;
                  }
                  currentReader = null;
                }
                if (nextOffset >= totalBytes) {
                  controller.close();
                  return;
                }
                const chunkEnd = Math.min(nextOffset + CHUNK_BYTES - 1, totalBytes - 1);
                const chHeaders = {
                  'User-Agent': winningUa,
                  'Range': `bytes=${nextOffset}-${chunkEnd}`
                };
                if (referer) chHeaders['Referer'] = referer;
                let chResp = await fetch(targetUrl, { headers: chHeaders });
                if (!chResp.ok && chResp.status !== 206) {
                  // Retry once with smaller 256 KB sub-chunk on throttled streams
                  try { await chResp.body?.cancel(); } catch (e) {}
                  const smallEnd = Math.min(nextOffset + (256 * 1024) - 1, totalBytes - 1);
                  chHeaders['Range'] = `bytes=${nextOffset}-${smallEnd}`;
                  chResp = await fetch(targetUrl, { headers: chHeaders });
                  if (!chResp.ok && chResp.status !== 206) {
                    controller.error(new Error(`Chunk fetch failed with HTTP ${chResp.status}`));
                    return;
                  }
                  currentReader = chResp.body.getReader();
                  nextOffset = smallEnd + 1;
                } else {
                  currentReader = chResp.body.getReader();
                  nextOffset = chunkEnd + 1;
                }
              }
            } catch (e) {
              controller.error(e);
            }
          },
          cancel() {
            try { currentReader?.cancel(); } catch (e) {}
          }
        });

        return new Response(stream, { status: 200, headers });
      }
    }

    if (contentLength) headers.set('Content-Length', contentLength);
    if (contentRange) headers.set('Content-Range', contentRange);
    if (acceptRanges) headers.set('Accept-Ranges', acceptRanges);

    return new Response(upstream.body, {
      status: upstream.status,
      headers
    });
  } catch (err) {
    return new Response(JSON.stringify({ error: err.message || 'Stream proxy failed' }), {
      status: 502,
      headers: { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' }
    });
  }
}
