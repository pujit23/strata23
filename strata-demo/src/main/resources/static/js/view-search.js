import { applyRowOrder, pcaPalette } from '/js/app.js';

let ctxApi = null;
let pcaData = null;
let lastSearch = null;
let hoveredId = null;
let maxQueryId = 99;
let inFlightId = 0;
let zoomToNeighbors = false;

const tbodyRefs = { flat: 'tbody-flat', hnsw: 'tbody-hnsw', pqRerank: 'tbody-pq' };

export async function initSearchView({ apiGet, st, stats }) {
  ctxApi = apiGet;
  maxQueryId = Math.max(0, (st.queryCount || 100) - 1);
  const qInput = document.getElementById('ctrl-q');
  qInput.max = String(maxQueryId);
  document.getElementById('pca-caveat').textContent =
    `PCA onto 2 dimensions discards ${Math.max(0, stats.dim - 2)} dimensions of variance; distances on screen are approximate.`;

  pcaData = await apiGet('/api/pca');
  document.getElementById('pca-sample-label').textContent =
    `${Number(pcaData.sampleCount).toLocaleString('en-US')} projected of ${Number(pcaData.totalBaseCount).toLocaleString('en-US')} base vectors`;

  qInput.addEventListener('change', () => {
    qInput.value = String(Math.max(0, Math.min(maxQueryId, Number.parseInt(qInput.value || '0', 10) || 0)));
    runSearch();
  });
  document.getElementById('ctrl-rand').addEventListener('click', () => {
    qInput.value = String(Math.floor(Math.random() * (maxQueryId + 1)));
    runSearch();
  });
  document.getElementById('ctrl-disagree').addEventListener('click', findDisagreeQuery);
  for (const id of ['ctrl-k', 'ctrl-ef', 'ctrl-r']) document.getElementById(id).addEventListener('change', () => runSearch());

  const zoomBtn = document.getElementById('btn-pca-zoom');
  zoomBtn.addEventListener('click', () => {
    zoomToNeighbors = !zoomToNeighbors;
    zoomBtn.setAttribute('aria-pressed', String(zoomToNeighbors));
    zoomBtn.textContent = zoomToNeighbors ? 'Show all' : 'Zoom to neighbors';
    drawPcaCanvas();
  });

  setupCanvasInteraction();
  await runSearch();
}

export function refreshSearchRender() {
  if (pcaData) drawPcaCanvas();
}

async function findDisagreeQuery() {
  if (!ctxApi) return;
  const k = document.getElementById('ctrl-k').value;
  const ef = document.getElementById('ctrl-ef').value;
  const r = document.getElementById('ctrl-r').value;
  const start = Number.parseInt(document.getElementById('ctrl-q').value || '0', 10) || 0;
  const statusEl = document.getElementById('search-status');
  statusEl.textContent = `Scanning queries from #${start + 1} for HNSW/PQ disagreement…`;

  for (let offset = 1; offset <= maxQueryId + 1; offset++) {
    const q = (start + offset) % (maxQueryId + 1);
    const data = await ctxApi(`/api/search?q=${q}&k=${k}&ef=${ef}&r=${r}`);
    if (data.hnsw.recallAtK < 1.0 || data.pqRerank.recallAtK < 1.0) {
      document.getElementById('ctrl-q').value = String(q);
      applySearchData(data);
      return;
    }
  }
  statusEl.textContent = `All ${maxQueryId + 1} loaded queries agree at k=${k}, ef=${ef}, R=${r}.`;
}

async function runSearch() {
  if (!ctxApi) return;
  const reqSeq = ++inFlightId;
  const q = Number.parseInt(document.getElementById('ctrl-q').value || '0', 10) || 0;
  const k = document.getElementById('ctrl-k').value;
  const ef = document.getElementById('ctrl-ef').value;
  const r = document.getElementById('ctrl-r').value;
  const statusEl = document.getElementById('search-status');
  statusEl.textContent = `Running Query #${q} (k=${k}, ef=${ef}, R=${r})…`;

  try {
    const data = await ctxApi(`/api/search?q=${q}&k=${k}&ef=${ef}&r=${r}`);
    if (reqSeq !== inFlightId) return;
    applySearchData(data);
  } catch (err) {
    if (reqSeq === inFlightId) statusEl.textContent = `Search failed: ${err.message}`;
  }
}

function applySearchData(data) {
  lastSearch = data;
  hoveredId = null;
  document.getElementById('flat-k-label').textContent = String(data.k);
  updateMetrics('flat', data.flat);
  updateMetrics('hnsw', data.hnsw);
  updateMetrics('pq', data.pqRerank);

  renderTable(document.getElementById(tbodyRefs.flat), data.flat.results, false);
  renderTable(document.getElementById(tbodyRefs.hnsw), data.hnsw.results, true);
  renderTable(document.getElementById(tbodyRefs.pqRerank), data.pqRerank.results, true);

  renderMissed('hnsw-missed', data.flat.results, data.hnsw.results);
  renderMissed('pq-missed', data.flat.results, data.pqRerank.results);
  drawPcaCanvas();
  document.getElementById('search-status').textContent =
    `Query #${data.queryId} · k=${data.k}, ef=${data.ef}, R=${data.r} · HNSW ${data.hnsw.recallAtK.toFixed(3)}, PQ ${data.pqRerank.recallAtK.toFixed(3)}`;
}

function updateMetrics(prefix, m) {
  document.getElementById(`${prefix}-ms`).textContent = `${m.medianMs.toFixed(3)} ms`;
  document.getElementById(`${prefix}-range`).textContent = `${m.minMs.toFixed(3)} – ${m.maxMs.toFixed(3)} ms`;
  document.getElementById(`${prefix}-recall`).textContent = m.recallAtK.toFixed(3);
}

function renderMissed(elId, exactRows, approxRows) {
  const got = new Set(approxRows.map((r) => r.id));
  const missed = exactRows.filter((r) => !got.has(r.id)).map((r) => `#${r.id}`);
  const el = document.getElementById(elId);
  el.classList.toggle('has-miss', missed.length > 0);
  el.textContent = missed.length === 0 ? 'Missed: none' : `Missed: ${missed.join(', ')}`;
}

function renderTable(tbody, rows, approx) {
  const prevTop = new Map();
  const existing = new Map();
  for (const tr of tbody.querySelectorAll('tr[data-id]')) {
    prevTop.set(tr.dataset.id, tr.getBoundingClientRect().top);
    existing.set(tr.dataset.id, tr);
  }
  const orderedNodes = rows.map((row, idx) => {
    let tr = existing.get(String(row.id));
    if (!tr) {
      tr = document.createElement('tr');
      tr.dataset.id = String(row.id);
      for (let c = 0; c < 3; c++) tr.appendChild(document.createElement('td'));
      tr.addEventListener('mouseenter', () => setHighlight(row.id));
      tr.addEventListener('mouseleave', () => setHighlight(null));
    }
    const cells = tr.children;
    const diff = approx && Boolean(row.differsFromExact);
    tr.classList.toggle('is-diff', diff);
    tr.classList.toggle('is-highlight', hoveredId === row.id);
    cells[0].textContent = String(idx + 1);
    cells[1].textContent = `#${row.id}`;
    if (approx) {
      cells[2].textContent = diff ? `Extra · ${row.score.toFixed(0)}` : '✓';
      cells[2].className = diff ? 'match-diff' : 'match-exact';
      cells[2].title = diff ? `Extra neighbor returned instead of exact top-k (L2² = ${row.score.toFixed(1)})` : `Matches Flat exact (L2² = ${row.score.toFixed(1)})`;
    } else {
      cells[2].textContent = row.score.toFixed(1);
    }
    return tr;
  });

  const orderedSet = new Set(orderedNodes);
  for (const [, tr] of existing.entries()) if (!orderedSet.has(tr)) tr.remove();
  applyRowOrder(tbody, orderedNodes, prevTop);
}

function setHighlight(pointId) {
  hoveredId = pointId;
  for (const tbodyId of Object.values(tbodyRefs)) {
    for (const tr of document.getElementById(tbodyId).querySelectorAll('tr[data-id]')) {
      tr.classList.toggle('is-highlight', pointId !== null && Number(tr.dataset.id) === pointId);
    }
  }
  drawPcaCanvas();
}

function setupCanvasInteraction() {
  const canvas = document.getElementById('pca-canvas');
  new ResizeObserver(() => drawPcaCanvas()).observe(canvas.parentElement);
  canvas.addEventListener('mousemove', (e) => {
    if (!lastSearch) return;
    const rect = canvas.getBoundingClientRect();
    const hit = findNearestPlotted(e.clientX - rect.left, e.clientY - rect.top, rect.width, rect.height);
    const tip = document.getElementById('pca-hover');
    if (hit) {
      tip.hidden = false;
      tip.textContent = `${hit.label} (${hit.pca[0].toFixed(1)}, ${hit.pca[1].toFixed(1)})`;
      if (hit.id !== hoveredId) setHighlight(hit.id);
    } else {
      tip.hidden = true;
      if (hoveredId !== null) setHighlight(null);
    }
  });
  canvas.addEventListener('mouseleave', () => {
    document.getElementById('pca-hover').hidden = true;
    if (hoveredId !== null) setHighlight(null);
  });
}

function computeBounds() {
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity;
  const expand = (pt) => {
    if (!pt) return;
    minX = Math.min(minX, pt[0]); maxX = Math.max(maxX, pt[0]);
    minY = Math.min(minY, pt[1]); maxY = Math.max(maxY, pt[1]);
  };
  if (!zoomToNeighbors || !lastSearch) for (const pt of pcaData.points) expand(pt);
  if (lastSearch) {
    expand(lastSearch.queryPca);
    for (const m of [lastSearch.flat, lastSearch.hnsw, lastSearch.pqRerank]) for (const r of m.results) expand(r.pca);
  }
  const pad = zoomToNeighbors ? 0.18 : 0.06;
  const dx = Math.max(1e-3, maxX - minX), dy = Math.max(1e-3, maxY - minY);
  return { minX: minX - dx * pad, maxX: maxX + dx * pad, minY: minY - dy * pad, maxY: maxY + dy * pad };
}

function findNearestPlotted(mx, my, w, h) {
  const b = computeBounds();
  const sx = (x) => ((x - b.minX) / (b.maxX - b.minX)) * (w - 28) + 14;
  const sy = (y) => h - (((y - b.minY) / (b.maxY - b.minY)) * (h - 28) + 14);
  const cands = [{ id: null, pca: lastSearch.queryPca, label: `Query #${lastSearch.queryId}` }];
  for (const [lbl, m] of [['Flat', lastSearch.flat], ['HNSW', lastSearch.hnsw], ['PQ', lastSearch.pqRerank]]) {
    for (const r of m.results) if (r.pca) cands.push({ id: r.id, pca: r.pca, label: `${lbl} #${r.id}` });
  }
  let best = null, bestD2 = 196;
  for (const c of cands) {
    const d2 = (sx(c.pca[0]) - mx) ** 2 + (sy(c.pca[1]) - my) ** 2;
    if (d2 < bestD2) { bestD2 = d2; best = c; }
  }
  return best;
}

function drawTag(g, x, y, dy, text, fg, bg, w, h) {
  g.font = '600 11px "IBM Plex Sans", sans-serif';
  const tw = g.measureText(text).width + 10;
  const tx = Math.max(6, Math.min(w - tw - 6, x + 10));
  const ty = Math.max(18, Math.min(h - 8, y + dy));
  g.fillStyle = bg;
  g.strokeStyle = fg;
  g.lineWidth = 1.2;
  g.fillRect(tx, ty - 13, tw, 17);
  g.strokeRect(tx, ty - 13, tw, 17);
  g.fillStyle = fg;
  g.fillText(text, tx + 5, ty - 1);
}

function drawPcaCanvas() {
  const canvas = document.getElementById('pca-canvas');
  const w = canvas.parentElement.clientWidth, h = canvas.parentElement.clientHeight;
  if (!w || !h || !pcaData) return;
  const dpr = window.devicePixelRatio || 1;
  canvas.width = Math.round(w * dpr);
  canvas.height = Math.round(h * dpr);
  const g = canvas.getContext('2d');
  g.setTransform(dpr, 0, 0, dpr, 0, 0);
  const pal = pcaPalette();

  g.fillStyle = pal.bg;
  g.fillRect(0, 0, w, h);
  const b = computeBounds();
  const sx = (x) => ((x - b.minX) / (b.maxX - b.minX)) * (w - 28) + 14;
  const sy = (y) => h - (((y - b.minY) / (b.maxY - b.minY)) * (h - 28) + 14);

  g.strokeStyle = pal.grid;
  g.lineWidth = 1;
  if (b.minX < 0 && b.maxX > 0) { const x0 = sx(0); g.beginPath(); g.moveTo(x0, 8); g.lineTo(x0, h - 8); g.stroke(); }
  if (b.minY < 0 && b.maxY > 0) { const y0 = sy(0); g.beginPath(); g.moveTo(8, y0); g.lineTo(w - 8, y0); g.stroke(); }

  g.globalAlpha = zoomToNeighbors ? 0.35 : 0.25;
  g.fillStyle = pal.muted;
  for (const pt of pcaData.points) {
    const px = sx(pt[0]), py = sy(pt[1]);
    if (px >= 0 && px <= w && py >= 0 && py <= h) g.fillRect(px - 1, py - 1, zoomToNeighbors ? 3 : 2.2, zoomToNeighbors ? 3 : 2.2);
  }
  g.globalAlpha = 1;
  if (!lastSearch) return;

  const base = document.documentElement.dataset.present === 'true' ? 6.5 : 5.5;
  const mark = (x, y, shape, col, sz, stroke) => {
    g.beginPath();
    if (shape === 'square') g.rect(x - sz, y - sz, sz * 2, sz * 2);
    else if (shape === 'circle') g.arc(x, y, sz, 0, Math.PI * 2);
    else if (shape === 'triangle') { g.moveTo(x, y - sz * 1.15); g.lineTo(x - sz, y + sz * 0.9); g.lineTo(x + sz, y + sz * 0.9); g.closePath(); }
    else { g.moveTo(x, y - sz); g.lineTo(x + sz, y); g.lineTo(x, y + sz); g.lineTo(x - sz, y); g.closePath(); }
    if (stroke) { g.strokeStyle = col; g.lineWidth = 2; g.stroke(); } else { g.fillStyle = col; g.fill(); }
  };

  for (const r of lastSearch.flat.results) if (r.pca) mark(sx(r.pca[0]), sy(r.pca[1]), 'square', pal.flat, base + 3.5 + (r.id === hoveredId ? 2 : 0), true);
  for (const r of lastSearch.hnsw.results) if (r.pca) mark(sx(r.pca[0]), sy(r.pca[1]), 'triangle', pal.hnsw, base + 0.5 + (r.id === hoveredId ? 2 : 0), false);
  for (const r of lastSearch.pqRerank.results) if (r.pca) mark(sx(r.pca[0]), sy(r.pca[1]), 'circle', pal.pq, base - 2.2 + (r.id === hoveredId ? 2 : 0), false);
  mark(sx(lastSearch.queryPca[0]), sy(lastSearch.queryPca[1]), 'diamond', pal.text, base + 3, false);

  const hGot = new Set(lastSearch.hnsw.results.map((r) => r.id));
  const pGot = new Set(lastSearch.pqRerank.results.map((r) => r.id));
  const missed = lastSearch.flat.results.find((r) => r.pca && (!hGot.has(r.id) || !pGot.has(r.id)));
  const extra = [...lastSearch.hnsw.results, ...lastSearch.pqRerank.results].find((r) => r.pca && r.differsFromExact);
  if (missed) drawTag(g, sx(missed.pca[0]), sy(missed.pca[1]), -8, `Missed #${missed.id}`, pal.flat, pal.surf, w, h);
  if (extra) drawTag(g, sx(extra.pca[0]), sy(extra.pca[1]), 18, `Extra #${extra.id}`, pal.fail, pal.surf, w, h);
}
