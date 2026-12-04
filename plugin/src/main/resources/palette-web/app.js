/*
 * Designed and developed by 2026 skydoves (Jaewoong Eum)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
'use strict';

// The bridge's access token arrives in the URL fragment, which the browser never sends to a server or in a
// Referer. It is removed from the address bar and kept for this tab only, so a reload still works.
const TOKEN_KEY = 'hotswan-bridge-token';
const token = takeToken();

function takeToken() {
  // Not decoded: the token is base64url, which never needs it, and a mangled link must not throw here.
  const match = /(?:^#|&)token=([^&]+)/.exec(location.hash);
  let value = match ? match[1] : '';
  if (match) history.replaceState(null, '', location.pathname + location.search);
  try {
    if (value) sessionStorage.setItem(TOKEN_KEY, value);
    else value = sessionStorage.getItem(TOKEN_KEY) || '';
  } catch (e) {
    console.warn('HotSwan Palette: session storage is unavailable, so a reload will need the original link.', e);
  }
  return value;
}

// fetch can carry the token as a header; an <img> source and sendBeacon cannot, so they use the query.
function apiFetch(path, options = {}) {
  const headers = Object.assign({}, options.headers, { 'X-HotSwan-Token': token });
  return fetch(path, Object.assign({}, options, { headers }));
}

function withToken(url) {
  return `${url}${url.includes('?') ? '&' : '?'}token=${encodeURIComponent(token)}`;
}

const state = {
  variants: [],
  themeFile: '',
  manual: false,
  liveId: null,
  selectedId: null,
};

const els = {
  grid: document.getElementById('grid'),
  status: document.getElementById('status'),
  toast: document.getElementById('toast'),
  footerInfo: document.getElementById('footer-info'),
};

let toastTimer = null;
function toast(message, kind = '') {
  els.toast.textContent = message;
  els.toast.className = `toast show ${kind}`;
  if (toastTimer) clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    els.toast.className = 'toast';
  }, 2200);
}

function showError(message) {
  els.grid.innerHTML = '';
  const div = document.createElement('div');
  div.className = 'error-banner';
  div.textContent = message;
  els.grid.appendChild(div);
  els.status.textContent = 'Error';
}

async function fetchSession() {
  try {
    const res = await apiFetch('/api/palette/session');
    if (res.status === 401) {
      showError('This page has no valid access token: it was opened without one, or HotSwan restarted since. Open the latest webUrl HotSwan returned (it ends in #token=…).');
      return;
    }
    if (!res.ok) {
      const body = await res.text();
      showError(`Session fetch failed (${res.status}): ${body}`);
      return;
    }
    const data = await res.json();
    state.variants = data.snapshots || [];
    state.themeFile = data.themeFile || '';
    state.manual = !!data.manual;
    if (state.variants.length === 0) {
      showError('No variants in this session. Trigger explore again.');
      return;
    }
    const modeLabel = state.manual
      ? 'Manual session — click a card to apply on device, click again to switch'
      : `Theme: ${state.themeFile} — click a card to live-preview on device`;
    els.status.textContent = `${modeLabel}`;
    els.footerInfo.textContent = `${state.variants.length} variants · click any thumbnail to apply on device · close window to revert to baseline`;
    renderGrid();
  } catch (e) {
    showError(`Network error: ${e.message}`);
  }
}

function isHexDark(hex) {
  const c = hex.replace('#', '');
  if (c.length !== 6 && c.length !== 8) return false;
  const start = c.length === 8 ? 2 : 0;
  const r = parseInt(c.substr(start, 2), 16);
  const g = parseInt(c.substr(start + 2, 2), 16);
  const b = parseInt(c.substr(start + 4, 2), 16);
  const luminance = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255;
  return luminance < 0.55;
}

function normalizeHex(hex) {
  if (!hex) return '#888888';
  let c = String(hex).replace('#', '').toUpperCase();
  if (c.length === 8) c = c.substr(2);
  if (c.length === 6) return `#${c}`;
  if (c.length === 3) return `#${c[0]}${c[0]}${c[1]}${c[1]}${c[2]}${c[2]}`;
  return '#888888';
}

function renderGrid() {
  els.grid.innerHTML = '';
  for (const v of state.variants) {
    const card = document.createElement('article');
    card.className = 'card';
    card.dataset.variantId = v.variantId;

    const shot = document.createElement('div');
    shot.className = 'shot';
    if (v.screenshotPath || (v.screenshotId != null && v.screenshotId >= 0)) {
      const img = document.createElement('img');
      img.alt = v.name;
      img.src = withToken((v.screenshotId != null && v.screenshotId >= 0)
        ? `/api/palette/screenshot?id=${encodeURIComponent(v.screenshotId)}`
        : `/api/palette/screenshot?path=${encodeURIComponent(v.screenshotPath)}`);
      img.loading = 'lazy';
      shot.appendChild(img);
    } else {
      shot.classList.add('empty');
      shot.textContent = 'No screenshot';
    }

    const meta = document.createElement('div');
    meta.className = 'meta';

    const titleRow = document.createElement('div');
    titleRow.className = 'title-row';
    const dot = document.createElement('span');
    dot.className = 'dot';
    const swatches = (v.swatches || []).map(normalizeHex);
    const dotColor = swatches.find((s) => isHexDark(s)) || swatches[2] || swatches[0] || '#8b5cf6';
    dot.style.background = dotColor;
    const title = document.createElement('h2');
    title.textContent = v.name;
    titleRow.appendChild(dot);
    titleRow.appendChild(title);

    const desc = document.createElement('p');
    desc.className = 'desc';
    desc.textContent = v.description || '';

    const sw = document.createElement('div');
    sw.className = 'swatches';
    if (swatches.length > 0) {
      for (let i = 0; i < 4; i++) {
        const cell = document.createElement('div');
        cell.className = 'sw';
        const hex = swatches[i] || swatches[swatches.length - 1] || '#444';
        cell.style.background = hex;
        cell.dataset.hex = hex;
        if (isHexDark(hex)) cell.classList.add('dark');
        sw.appendChild(cell);
      }
    }

    meta.appendChild(titleRow);
    meta.appendChild(desc);
    if (swatches.length > 0) meta.appendChild(sw);

    card.appendChild(shot);
    card.appendChild(meta);
    card.addEventListener('click', () => onCardClick(v.variantId));
    els.grid.appendChild(card);
  }
}

let clickDebounce = null;
async function onCardClick(id) {
  state.selectedId = id;
  for (const card of els.grid.querySelectorAll('.card')) {
    card.classList.toggle('selected', card.dataset.variantId === id);
  }
  if (clickDebounce) clearTimeout(clickDebounce);
  clickDebounce = setTimeout(() => applyOnDevice(id), 120);
}

async function applyOnDevice(id) {
  const variant = state.variants.find((v) => v.variantId === id);
  if (!variant) return;
  toast(`Applying ${variant.name} on device…`);
  try {
    const res = await apiFetch('/api/palette/preview', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ variantId: id }),
    });
    const data = await res.json().catch(() => ({}));
    if (res.ok && data.success !== false) {
      state.liveId = id;
      for (const card of els.grid.querySelectorAll('.card')) {
        card.classList.toggle('live', card.dataset.variantId === id);
      }
      toast(`${variant.name} applied`, 'success');
    } else {
      const detail = data.error || `HTTP ${res.status}`;
      toast(`Apply failed: ${detail}`, 'error');
    }
  } catch (e) {
    toast(`Network error: ${e.message}`, 'error');
  }
}

window.addEventListener('beforeunload', () => {
  navigator.sendBeacon(withToken('/api/palette/reset'), '');
});

fetchSession();
