// web/transcript.js
// Frontend controller for HK Downloader Pro AI Video Transcript Generator

(function () {
  'use strict';

  function hkComputeChecksum(str) {
    let h = 2166136261;
    for (let i = 0; i < str.length; i++) {
      h ^= str.charCodeAt(i);
      h = Math.imul(h, 16777619);
    }
    return (h >>> 0).toString(36);
  }

  function makeClientToken(keySlice) {
    const ts = String(Date.now());
    const sig = hkComputeChecksum(`${ts}:${keySlice}:hk-tx-v1`);
    return `v1:${ts}:${sig}`;
  }

  function fmtTime(sec) {
    const s = Math.max(0, Math.floor(sec || 0));
    const hrs = Math.floor(s / 3600);
    const mins = Math.floor((s % 3600) / 60);
    const rem = s % 60;
    const pad = (n) => String(n).padStart(2, '0');
    return hrs > 0 ? `${hrs}:${pad(mins)}:${pad(rem)}` : `${pad(mins)}:${pad(rem)}`;
  }

  function fmtSrtTime(sec, useDot) {
    const msTotal = Math.max(0, Math.round((sec || 0) * 1000));
    const hrs = Math.floor(msTotal / 3600000);
    const mins = Math.floor((msTotal % 3600000) / 60000);
    const s = Math.floor((msTotal % 60000) / 1000);
    const ms = msTotal % 1000;
    const pad = (n, w = 2) => String(n).padStart(w, '0');
    return `${pad(hrs)}:${pad(mins)}:${pad(s)}${useDot ? '.' : ','}${pad(ms, 3)}`;
  }

  function buildSrt(segments) {
    return segments.map((seg, i) => {
      const start = fmtSrtTime(seg.start, false);
      const end = fmtSrtTime(Math.max(seg.end || seg.start + 1.5, seg.start + 0.5), false);
      return `${i + 1}\n${start} --> ${end}\n${seg.text}`;
    }).join('\n\n');
  }

  function buildVtt(segments) {
    const body = segments.map((seg) => {
      const start = fmtSrtTime(seg.start, true);
      const end = fmtSrtTime(Math.max(seg.end || seg.start + 1.5, seg.start + 0.5), true);
      return `${start} --> ${end}\n${seg.text}`;
    }).join('\n\n');
    return `WEBVTT\n\n${body}`;
  }

  function groupParagraphs(segments) {
    const paras = [];
    let buf = [];
    for (let i = 0; i < segments.length; i++) {
      buf.push(segments[i].text.trim());
      const joinedLen = buf.join(' ').length;
      if (buf.length >= 5 || joinedLen >= 340 || /[.!?]\s*$/.test(segments[i].text) && joinedLen >= 180) {
        paras.push(buf.join(' '));
        buf = [];
      }
    }
    if (buf.length) paras.push(buf.join(' '));
    return paras;
  }

  function escapeHtml(str) {
    return String(str || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function safeFilename(title, ext) {
    const clean = String(title || 'transcript')
      .replace(/[^a-zA-Z0-9\s-_]/g, '')
      .trim()
      .replace(/\s+/g, '_')
      .slice(0, 60) || 'transcript';
    return `${clean}.${ext}`;
  }

  function downloadFile(content, filename, mime) {
    const blob = new Blob([content], { type: mime || 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  function showToast(msg, type) {
    const box = document.getElementById('toastContainer');
    if (!box) return;
    const t = document.createElement('div');
    t.className = `toast ${type || 'info'}`;
    t.textContent = msg;
    t.style.cssText = 'padding:10px 16px;border-radius:12px;font-size:13px;font-weight:600;color:#fff;background:rgba(15,23,42,.95);border:1px solid rgba(34,211,238,.45);box-shadow:0 10px 30px rgba(0,0,0,.45);margin-bottom:8px;';
    if (type === 'error') t.style.borderColor = 'rgba(239,68,68,.6)';
    if (type === 'success') t.style.borderColor = 'rgba(46,230,160,.6)';
    box.appendChild(t);
    setTimeout(() => t.remove(), 3500);
  }

  // DOM refs
  const urlInput = document.getElementById('txUrlInput');
  const goBtn = document.getElementById('txGoBtn');
  const langSelect = document.getElementById('txLangSelect');
  const honeypot = document.getElementById('txWebsiteHp');
  const statusEl = document.getElementById('txStatus');
  const errorBox = document.getElementById('txErrorBox');
  const resultCard = document.getElementById('txResultCard');
  const byokDetails = document.getElementById('txByokDetails');
  const byokInput = document.getElementById('txByokKey');
  const byokSaveBtn = document.getElementById('txByokSave');
  const byokClearBtn = document.getElementById('txByokClear');

  const metaThumb = document.getElementById('txThumb');
  const metaTitle = document.getElementById('txTitle');
  const metaBadges = document.getElementById('txBadges');
  const searchInput = document.getElementById('txSearchInput');
  const viewBody = document.getElementById('txViewBody');

  const btnCopy = document.getElementById('txBtnCopy');
  const btnTxt = document.getElementById('txBtnTxt');
  const btnSrt = document.getElementById('txBtnSrt');
  const btnVtt = document.getElementById('txBtnVtt');
  const btnSum = document.getElementById('txBtnSummary');
  const btnDlVideo = document.getElementById('txBtnDlVideo');
  const summaryCard = document.getElementById('txSummaryCard');
  const summaryBody = document.getElementById('txSummaryBody');

  let currentData = null;
  let currentUrl = '';
  let activeTab = 'timestamped';
  let statusTimer = null;

  // Load session-only BYOK key
  try {
    const saved = sessionStorage.getItem('hk_groq_key');
    if (saved && byokInput) byokInput.value = saved;
  } catch {}

  if (byokSaveBtn) {
    byokSaveBtn.addEventListener('click', () => {
      const k = (byokInput.value || '').trim();
      try {
        if (k) sessionStorage.setItem('hk_groq_key', k);
        else sessionStorage.removeItem('hk_groq_key');
      } catch {}
      showToast(k ? 'Groq key saved for this tab session only.' : 'Groq key cleared.', 'success');
    });
  }
  if (byokClearBtn) {
    byokClearBtn.addEventListener('click', () => {
      byokInput.value = '';
      try { sessionStorage.removeItem('hk_groq_key'); } catch {}
      showToast('Groq key cleared.', 'info');
    });
  }

  function updateGoButtonLabel() {
    goBtn.textContent = urlInput.value.trim() ? 'TRANSCRIBE' : 'PASTE';
  }
  urlInput.addEventListener('input', updateGoButtonLabel);

  function setStatus(msg, active) {
    statusEl.innerHTML = active
      ? `<span class="tx-pulse"></span> ${escapeHtml(msg)}`
      : (msg ? escapeHtml(msg) : '&nbsp;');
  }

  function showError(msg, opts = {}) {
    errorBox.classList.remove('hidden');
    errorBox.innerHTML = `<div>${escapeHtml(msg)}</div>${opts.hint ? `<div style="margin-top:6px;font-size:12px;color:var(--mut);">${opts.hint}</div>` : ''}`;
  }

  function clearError() {
    errorBox.classList.add('hidden');
    errorBox.innerHTML = '';
  }

  function startStatusCycle() {
    const steps = [
      'VALIDATING LINK & SECURITY...',
      'CHECKING INSTANT CAPTIONS / AUDIO...',
      'TRANSCRIBING WITH AI...'
    ];
    let i = 0;
    setStatus(steps[0], true);
    clearInterval(statusTimer);
    statusTimer = setInterval(() => {
      i = Math.min(i + 1, steps.length - 1);
      setStatus(steps[i], true);
    }, 3200);
  }

  function stopStatusCycle(finalMsg) {
    clearInterval(statusTimer);
    statusTimer = null;
    setStatus(finalMsg || '', false);
  }

  function renderActiveTab() {
    if (!currentData) return;
    const segs = currentData.segments || [];
    const query = (searchInput.value || '').trim().toLowerCase();

    if (activeTab === 'timestamped') {
      const filtered = query ? segs.filter(s => s.text.toLowerCase().includes(query)) : segs;
      if (!filtered.length) {
        viewBody.innerHTML = `<div class="tx-empty">No lines match "${escapeHtml(query)}".</div>`;
        return;
      }
      const highlight = (txt) => {
        const safe = escapeHtml(txt);
        if (!query) return safe;
        const re = new RegExp(`(${query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')})`, 'gi');
        return safe.replace(re, '<mark class="tx-mark">$1</mark>');
      };
      viewBody.innerHTML = filtered.map(s => `
        <div class="tx-seg">
          <span class="tx-ts">${fmtTime(s.start)}</span>
          <span class="tx-txt">${highlight(s.text)}</span>
        </div>
      `).join('');
    } else if (activeTab === 'clean') {
      const paras = groupParagraphs(segs);
      const filtered = query ? paras.filter(p => p.toLowerCase().includes(query)) : paras;
      if (!filtered.length) {
        viewBody.innerHTML = `<div class="tx-empty">No text matches "${escapeHtml(query)}".</div>`;
        return;
      }
      viewBody.innerHTML = filtered.map(p => `<p class="tx-para">${escapeHtml(p)}</p>`).join('');
    } else {
      const srt = buildSrt(segs);
      viewBody.innerHTML = `<pre class="tx-pre">${escapeHtml(srt)}</pre>`;
    }
  }

  function getActiveTabText() {
    if (!currentData) return '';
    const segs = currentData.segments || [];
    if (activeTab === 'timestamped') {
      return segs.map(s => `[${fmtTime(s.start)}] ${s.text}`).join('\n');
    }
    if (activeTab === 'clean') {
      return groupParagraphs(segs).join('\n\n');
    }
    return buildSrt(segs);
  }

  // Tab switching
  document.querySelectorAll('.tx-tab').forEach(tabBtn => {
    tabBtn.addEventListener('click', () => {
      document.querySelectorAll('.tx-tab').forEach(b => b.classList.remove('active'));
      tabBtn.classList.add('active');
      activeTab = tabBtn.dataset.tab;
      renderActiveTab();
    });
  });

  if (searchInput) {
    searchInput.addEventListener('input', renderActiveTab);
  }

  if (btnCopy) {
    btnCopy.addEventListener('click', async () => {
      const text = getActiveTabText();
      if (!text) return;
      try {
        await navigator.clipboard.writeText(text);
        showToast('Copied to clipboard!', 'success');
      } catch {
        showToast('Copy failed — select text manually.', 'error');
      }
    });
  }

  if (btnTxt) {
    btnTxt.addEventListener('click', () => {
      if (!currentData) return;
      const content = groupParagraphs(currentData.segments || []).join('\n\n');
      downloadFile(content, safeFilename(currentData.title, 'txt'), 'text/plain;charset=utf-8');
    });
  }

  if (btnSrt) {
    btnSrt.addEventListener('click', () => {
      if (!currentData) return;
      downloadFile(buildSrt(currentData.segments || []), safeFilename(currentData.title, 'srt'), 'application/x-subrip;charset=utf-8');
    });
  }

  if (btnVtt) {
    btnVtt.addEventListener('click', () => {
      if (!currentData) return;
      downloadFile(buildVtt(currentData.segments || []), safeFilename(currentData.title, 'vtt'), 'text/vtt;charset=utf-8');
    });
  }

  if (btnSum) {
    btnSum.addEventListener('click', async () => {
      if (!currentData?.fullText) return;
      btnSum.disabled = true;
      const prev = btnSum.textContent;
      btnSum.textContent = '⏳ Summarizing...';
      summaryCard.classList.remove('hidden');
      summaryBody.innerHTML = '<div class="tx-empty">Generating AI summary &amp; key takeaways...</div>';
      try {
        const title = currentData.title || 'Video';
        const headers = {
          'Content-Type': 'application/json',
          'X-HK-Client': makeClientToken(title.trim().slice(0, 32))
        };
        const userKey = (byokInput?.value || '').trim();
        if (userKey) headers['X-User-Groq-Key'] = userKey;

        const resp = await fetch('/api/transcript', {
          method: 'POST',
          headers,
          body: JSON.stringify({
            action: 'summarize',
            title,
            transcript: currentData.fullText,
            website: honeypot?.value || ''
          })
        });
        const data = await resp.json();
        if (!resp.ok) {
          if (data.code === 'GROQ_KEY_MISSING' && byokDetails) byokDetails.open = true;
          throw new Error(data.error || `HTTP ${resp.status}`);
        }
        const pts = (data.keyPoints || []).map(p => `<li>${escapeHtml(p)}</li>`).join('');
        summaryBody.innerHTML = `
          <p class="tx-para" style="margin-bottom:10px;">${escapeHtml(data.summary)}</p>
          ${pts ? `<ul class="tx-sum-list">${pts}</ul>` : ''}
        `;
      } catch (e) {
        summaryBody.innerHTML = `<div class="tx-empty" style="color:#f87171;">${escapeHtml(e.message)}</div>`;
      } finally {
        btnSum.disabled = false;
        btnSum.textContent = prev;
      }
    });
  }

  function renderResult(data, rawUrl) {
    currentData = data;
    currentUrl = rawUrl;
    resultCard.classList.remove('hidden');
    summaryCard.classList.add('hidden');
    searchInput.value = '';

    metaThumb.innerHTML = data.thumbnail
      ? `<img src="${escapeHtml(data.thumbnail)}" alt="Thumbnail" style="width:100%;height:100%;object-fit:cover;border-radius:10px;">`
      : '&#9654;';
    metaTitle.textContent = data.title || 'Video Transcript';

    const sourceBadge = data.source === 'youtube-captions'
      ? '<span class="tx-badge mint">⚡ Instant Captions</span>'
      : '<span class="tx-badge purple">🤖 Groq Whisper AI</span>';
    const cacheBadge = data.cached ? '<span class="tx-badge">Cached</span>' : '';

    metaBadges.innerHTML = [
      `<span class="tx-badge cyan">${escapeHtml(data.platform || 'Video')}</span>`,
      sourceBadge,
      cacheBadge,
      data.duration ? `<span class="tx-badge">${fmtTime(data.duration)}</span>` : '',
      data.language ? `<span class="tx-badge">${escapeHtml(String(data.language).toUpperCase())}</span>` : '',
      `<span class="tx-badge">${Number(data.wordCount || 0).toLocaleString()} words</span>`
    ].filter(Boolean).join('');

    btnDlVideo.href = `/?url=${encodeURIComponent(rawUrl)}`;
    renderActiveTab();
  }

  async function runTranscribe() {
    const rawUrl = urlInput.value.trim();
    if (!rawUrl) {
      try {
        const clip = await navigator.clipboard.readText();
        if (clip && clip.trim()) {
          urlInput.value = clip.trim();
          updateGoButtonLabel();
          return runTranscribe();
        }
      } catch {}
      urlInput.focus();
      showToast('Paste a video link first.', 'info');
      return;
    }

    clearError();
    resultCard.classList.add('hidden');
    goBtn.disabled = true;
    startStatusCycle();

    try {
      const headers = {
        'Content-Type': 'application/json',
        'X-HK-Client': makeClientToken(rawUrl.slice(0, 32))
      };
      const userKey = (byokInput?.value || '').trim();
      if (userKey) headers['X-User-Groq-Key'] = userKey;

      const resp = await fetch('/api/transcript', {
        method: 'POST',
        headers,
        body: JSON.stringify({
          action: 'transcribe',
          url: rawUrl,
          language: langSelect?.value || 'auto',
          website: honeypot?.value || ''
        })
      });

      const data = await resp.json().catch(() => ({}));
      if (!resp.ok) {
        if (data.code === 'GROQ_KEY_MISSING' && byokDetails) {
          byokDetails.open = true;
          showError(data.error || 'Groq API key required for Whisper AI.', {
            hint: 'Get a free key at <a href="https://console.groq.com/keys" target="_blank" rel="noopener" style="color:var(--cy);">console.groq.com/keys</a> and paste it in the Optional Groq Key box above.'
          });
          stopStatusCycle('AI KEY NEEDED');
          return;
        }
        throw new Error(data.error || `Request failed (HTTP ${resp.status})`);
      }

      stopStatusCycle(`TRANSCRIPT READY · ${Number(data.wordCount || 0).toLocaleString()} WORDS`);
      renderResult(data, rawUrl);
      showToast('Transcript generated!', 'success');
    } catch (e) {
      stopStatusCycle('');
      showError(e.message || 'Could not generate transcript.');
      showToast('Transcript failed.', 'error');
    } finally {
      goBtn.disabled = false;
      updateGoButtonLabel();
    }
  }

  goBtn.addEventListener('click', runTranscribe);
  urlInput.addEventListener('keydown', (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      runTranscribe();
    }
  });

  // Auto-run if ?url= query param is provided
  const qp = new URLSearchParams(window.location.search).get('url');
  if (qp) {
    urlInput.value = qp;
    updateGoButtonLabel();
    setTimeout(runTranscribe, 200);
  }
})();
