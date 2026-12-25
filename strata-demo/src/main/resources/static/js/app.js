import { initSearchView, refreshSearchRender } from '/js/view-search.js';
import { initBenchmarksView, refreshBenchmarksCharts } from '/js/view-benchmarks.js';
import { initMemoryView } from '/js/view-memory.js';
import { initDurabilityView } from '/js/view-durability.js';
import { initArchitectureView } from '/js/view-architecture.js';

const TOKEN = document.querySelector('meta[name="strata-token"]')?.content || '';
const VIEW_META = {
  search: { title: 'Live Vector Search & 2D Map', badge: 'LIVE', kind: 'live', subtitle: 'Three ways to find the most similar vectors: check all of them, follow a graph, or compare compressed copies.' },
  benchmarks: { title: 'Recorded Benchmarks', badge: 'RECORDED', kind: 'recorded', subtitle: 'Single-laptop JMH and report measurements from benchmarks/results/*.md.' },
  memory: { title: 'Memory & PQ Accounting', badge: 'LIVE', kind: 'live', subtitle: 'Real off-heap footprint comparisons and 100-query codes-only vs re-ranked recall.' },
  durability: { title: 'Durability Lab', badge: 'LIVE', kind: 'live', subtitle: 'Interactive WAL, sealed segment, torn-tail, and child-JVM kill recovery.' },
  architecture: { title: 'Architecture & Known Limits', badge: 'DOCS', kind: 'docs', subtitle: 'Module boundaries, shipped components, unbuilt stages, and documented limits.' }
};

let statusReady = false;
let lastStatus = null;
let engineStats = null;
let searchBooted = false;
let currentView = 'search';
let pollTimer = null;

async function apiGet(path) {
  let res;
  try {
    res = await fetch(path, { headers: { 'Accept': 'application/json' } });
  } catch (netErr) {
    console.error(`STRATA network error requesting ${path}:`, netErr);
    const err = new Error('The local demo server is unreachable.');
    err.isNetwork = true;
    throw err;
  }
  const body = await res.json();
  if (!res.ok) {
    const err = new Error(body.error || `HTTP ${res.status}`);
    err.status = res.status;
    throw err;
  }
  return body;
}

function getSchemeMeta() {
  return document.querySelector('meta[name="color-scheme"]');
}

function currentEffectiveTheme() {
  const content = getSchemeMeta().content;
  if (content === 'light' || content === 'dark') return content;
  return window.matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
}

function syncThemeButton() {
  const btn = document.getElementById('btn-theme');
  const dark = currentEffectiveTheme() === 'dark';
  btn.setAttribute('aria-pressed', String(!dark));
  btn.setAttribute('aria-label', dark ? 'Switch to light theme' : 'Switch to dark theme');
}

function toggleTheme() {
  const next = currentEffectiveTheme() === 'dark' ? 'light' : 'dark';
  getSchemeMeta().content = next;
  try { localStorage.setItem('strata-scheme', next); } catch (_) {}
  syncThemeButton();
  refreshSearchRender();
  refreshBenchmarksCharts();
}

function togglePresent() {
  const html = document.documentElement;
  const next = html.dataset.present !== 'true';
  html.dataset.present = String(next);
  document.getElementById('btn-present').setAttribute('aria-pressed', String(next));
  refreshSearchRender();
}

function selectView(viewId) {
  const key = VIEW_META[viewId] ? viewId : 'search';
  currentView = key;
  const meta = VIEW_META[key];
  document.querySelectorAll('.stratum-btn').forEach((btn) => {
    const active = btn.dataset.view === key;
    btn.classList.toggle('is-active', active);
    if (active) btn.setAttribute('aria-current', 'page');
    else btn.removeAttribute('aria-current');
  });
  document.getElementById('view-title').textContent = meta.title;
  document.getElementById('view-subtitle').textContent = meta.subtitle;
  const badge = document.getElementById('view-badge');
  badge.className = `badge badge-kind-${meta.kind}`;
  const shapeCls = meta.kind === 'live' ? 'b-dot' : (meta.kind === 'recorded' ? 'b-ring' : 'b-box');
  badge.replaceChildren(Object.assign(document.createElement('span'), { className: shapeCls }), document.createTextNode(meta.badge));
  document.title = `${meta.title} | STRATA`;

  for (const v of Object.keys(VIEW_META)) {
    const el = document.getElementById(`view-${v}`);
    if (el) el.hidden = v !== key;
  }
  if (key === 'search') refreshSearchRender();
  else if (key === 'benchmarks') initBenchmarksView({ apiGet });
  else if (key === 'memory') initMemoryView({ apiGet, getLastStatus: () => lastStatus });
  else if (key === 'durability') initDurabilityView({ apiGet, token: TOKEN });
  else if (key === 'architecture') initArchitectureView();
}

async function pollStatus() {
  if (pollTimer !== null) { window.clearTimeout(pollTimer); pollTimer = null; }
  const banner = document.getElementById('loading-banner');
  const loadingText = document.getElementById('loading-text');
  try {
    const st = await apiGet('/api/status');
    lastStatus = st;
    banner.classList.remove('is-error');
    document.getElementById('meta-phase').textContent = st.phase;
    document.getElementById('meta-n').textContent = Number(st.n).toLocaleString('en-US');
    document.getElementById('meta-train').textContent = Number(st.trainSize).toLocaleString('en-US');
    document.getElementById('meta-simd').textContent = `${st.simdBits}-bit`;
    document.getElementById('meta-heap').textContent = `${Number(st.maxHeapMiB).toLocaleString('en-US')} MiB`;

    const modePill = document.getElementById('mode-pill');
    modePill.hidden = false;
    modePill.textContent = st.quickMode
      ? `Quick rehearsal: ${Number(st.n).toLocaleString('en-US')} base / ${Number(st.trainSize).toLocaleString('en-US')} PQ train`
      : `Full SIFT1M prefix: ${Number(st.n).toLocaleString('en-US')} base / ${Number(st.trainSize).toLocaleString('en-US')} PQ train`;

    if (st.phase === 'FAILED') {
      banner.hidden = false;
      banner.classList.add('is-error');
      loadingText.textContent = `Startup failed: ${st.error || 'Unknown startup error'}`;
      return;
    }
    if (!st.ready) {
      statusReady = false;
      banner.hidden = false;
      loadingText.textContent = `Loading SIFT engine: ${st.phase} (${(st.phaseElapsedMs / 1000).toFixed(1)}s) — Benchmarks and Architecture are ready to view now.`;
      pollTimer = window.setTimeout(pollStatus, 400);
      return;
    }
    banner.hidden = true;
    statusReady = true;
    if (!searchBooted) {
      searchBooted = true;
      engineStats = await apiGet('/api/stats');
      await initSearchView({ apiGet, st, stats: engineStats, token: TOKEN });
    }
    if (currentView === 'memory') initMemoryView({ apiGet, getLastStatus: () => lastStatus });
    pollTimer = window.setTimeout(pollStatus, 5000);
  } catch (err) {
    statusReady = false;
    document.getElementById('meta-phase').textContent = err.isNetwork ? 'OFFLINE' : 'ERROR';
    banner.hidden = false;
    banner.classList.add('is-error');
    loadingText.textContent = err.isNetwork
      ? 'Server unreachable — confirm the local strata-demo process is running on this host and port.'
      : `Status check failed: ${err.message}`;
    pollTimer = window.setTimeout(pollStatus, 2000);
  }
}

export function applyRowOrder(tbody, orderedNodes, prevTop) {
  const canMoveBefore = typeof tbody.moveBefore === 'function';
  for (const tr of orderedNodes) {
    if (canMoveBefore && tr.isConnected) tbody.moveBefore(tr, null);
    else tbody.append(tr);
  }
  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) return;
  for (const tr of orderedNodes) {
    const oldY = prevTop.get(tr.dataset.id);
    if (oldY === undefined) continue;
    const dy = oldY - tr.getBoundingClientRect().top;
    if (Math.abs(dy) < 1) continue;
    tr.style.transition = 'none';
    tr.style.transform = `translateY(${dy}px)`;
    requestAnimationFrame(() => {
      tr.style.transition = 'transform 220ms ease-out';
      tr.style.transform = '';
    });
  }
}

export function pcaPalette() {
  const scheme = document.querySelector('meta[name="color-scheme"]')?.content || 'dark';
  const isLight = scheme === 'light' || (scheme === 'light dark' && window.matchMedia('(prefers-color-scheme: light)').matches);
  return isLight
    ? { bg: '#F4F7FA', surf: '#FFFFFF', grid: '#C5D1DE', muted: '#41556B', text: '#0F1B2A', flat: '#00669E', hnsw: '#945B00', pq: '#993D70', fail: '#B84200' }
    : { bg: '#0F1B2A', surf: '#172538', grid: '#2C4260', muted: '#9FB1C6', text: '#E9EFF6', flat: '#56B4E9', hnsw: '#E69F00', pq: '#CC79A7', fail: '#FF7B72' };
}

document.addEventListener('DOMContentLoaded', () => {
  syncThemeButton();
  document.getElementById('btn-theme').addEventListener('click', toggleTheme);
  document.getElementById('btn-present').addEventListener('click', togglePresent);
  document.querySelectorAll('.stratum-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      window.location.hash = btn.dataset.view;
      selectView(btn.dataset.view);
    });
  });
  document.addEventListener('keydown', (e) => {
    const tag = e.target?.tagName;
    if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return;
    if ((e.key === 'p' || e.key === 'P') && !e.ctrlKey && !e.metaKey && !e.altKey) togglePresent();
  });
  const initialHash = window.location.hash.replace('#', '');
  selectView(initialHash || 'search');
  pollStatus();
});
