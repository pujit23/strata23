let loaded = false;
let showTables = false;
let cachedData = null;

export async function initBenchmarksView({ apiGet }) {
  if (loaded) {
    renderCharts();
    return;
  }
  loaded = true;
  const root = document.getElementById('view-benchmarks');
  cachedData = await apiGet('/api/benchmarks');
  const d = cachedData;

  root.className = 'view-panel view-stack';
  root.innerHTML = `
    <div class="callout-banner">
      <div>
        <strong>Scope &amp; verdict honesty:</strong> Recorded on one laptop (<code>${d.environment.cpu}</code>, ${d.environment.localSimdBits}-bit AVX2, ${d.environment.disk}, ${d.environment.heapFlag}). Stage 2 gate criteria (Recall@10 &ge; 0.95, &ge; 5x Flat QPS) were defined on synthetic uniform random data (where HNSW <strong>fails</strong> at 0.6712 recall); the SIFT1M 100k-prefix pass at ef=32 (0.9528) was accepted by the project author.
      </div>
      <button id="btn-bench-tables" type="button" class="btn-secondary" aria-pressed="false">Show raw tables &amp; provenance</button>
    </div>
    <div class="bench-grid">
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Stage 2: HNSW Recall@10 vs efSearch</h2>
            <p class="card-sub">100,000 vectors, 128d Euclidean, 1,000 queries (M=16, efC=200)</p>
          </div>
          <div class="verdict-pair">
            <span class="pill-pass" title="Accepted by the project author on SIFT1M 100k prefix at efSearch=32 (mean 47.39x)">&check; SIFT 100k Pass (ef=32)</span>
            <span class="pill-fail" title="Original uniform-random Stage 2 gate failed at 0.6712 / 4.22x">&times; Uniform Fail</span>
          </div>
        </header>
        <div id="hnsw-legend" class="chart-legend"></div>
        <div id="chart-hnsw" class="chart-box"></div>
        <p id="hnsw-chart-tip" class="chart-note">Both curves show HNSW (amber). Hover points for exact mean QPS, speedup vs Flat, and provenance commit.</p>
      </article>
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Stage 3: Product Quantization Recall vs Shortlist R</h2>
            <p class="card-sub">SIFT1M 100k prefix, trained on 100k sift_learn, R=0 codes-only vs R&gt;0 re-rank</p>
          </div>
          <div class="verdict-pair">
            <span class="pill-pass" title="G1 >= 16x code store (32.00x), G2 >= 0.90 (0.9909), G3 >= 1.0x (1.61x-2.43x across 3 JVMs)">&check; G1 32.00x &middot; G2 0.9909 &middot; G3 ~1.5x&ndash;2.5x</span>
          </div>
        </header>
        <div id="pq-legend" class="chart-legend"></div>
        <div id="chart-pq" class="chart-box"></div>
        <p id="pq-chart-tip" class="chart-note">At top-k=10, R=10 equals R=0 because re-ranking 10 candidates only reorders them. R axis is categorical (non-linear).</p>
      </article>
    </div>
    <article class="panel-card">
      <header class="card-head">
        <div>
          <h2>Stage 4a &amp; 4b: Checkpointed Open, WAL Throughput &amp; Segment Scaling</h2>
          <p class="card-sub">ESSENCORE SATA SSD, warm OS page cache, N=100,000, dim=128</p>
        </div>
      </header>
      <div class="storage-bars" id="bench-storage-bars"></div>
      <div class="bench-subgrid" id="bench-stage4-tables"></div>
      <p class="chart-note">Bars above compare time in milliseconds only; throughput and multi-segment latency are tabulated below. Segment search tested clean segments with 0 deleted slots.</p>
    </article>
    <div id="bench-raw-tables" class="bench-raw" hidden></div>`;

  renderCharts();
  renderStorageSection(d.stage4aWal, d.stage4bSegments);
  renderRawTables(d);

  const btn = document.getElementById('btn-bench-tables');
  btn.addEventListener('click', () => {
    showTables = !showTables;
    btn.setAttribute('aria-pressed', String(showTables));
    document.getElementById('bench-raw-tables').hidden = !showTables;
  });
}

export function refreshBenchmarksCharts() {
  if (loaded && cachedData) renderCharts();
}

function renderCharts() {
  if (!cachedData) return;
  const isLight = (document.querySelector('meta[name="color-scheme"]')?.content || '') === 'light';
  renderHnswSvg(cachedData.stage2SiftTrackA, cachedData.stage2UniformGate, isLight);
  renderPqSvg(cachedData.stage3PqSweep, isLight);
}

function renderLegend(elId, items) {
  document.getElementById(elId).innerHTML = items.map((s) =>
    `<span class="legend-item" style="color:${s.color}"><span class="legend-line ${s.dashed ? 'is-dashed' : ''}"></span><span>${s.label}</span></span>`
  ).join('');
}

function svgLineChart({ w, h, xLabels, xTitle, yTitle, series, threshold, gateLeft, directLabels, categoricalTicks, formatTip, isLight }) {
  const padL = 54, padR = 20, padT = 16, padB = 40;
  const cw = w - padL - padR, ch = h - padT - padB;
  const sx = (i) => padL + (i / Math.max(1, xLabels.length - 1)) * cw;
  const sy = (v) => padT + (1 - v) * ch;
  const gridCol = isLight ? '#C5D1DE' : '#2C4260';
  const txtCol = isLight ? '#41556B' : '#9FB1C6';
  const passCol = isLight ? '#007554' : '#009E73';

  let out = `<svg viewBox="0 0 ${w} ${h}" role="img" aria-label="Benchmark recall line chart">`;
  for (const tick of [0, 0.25, 0.5, 0.75, 1.0]) {
    const y = sy(tick).toFixed(1);
    out += `<line x1="${padL}" y1="${y}" x2="${w - padR}" y2="${y}" stroke="${gridCol}" stroke-width="1"/>`;
    out += `<text x="${padL - 7}" y="${Number(y) + 4}" text-anchor="end" fill="${txtCol}" font-size="11">${tick.toFixed(2)}</text>`;
  }
  out += `<text transform="rotate(-90 14 ${padT + ch / 2})" x="14" y="${padT + ch / 2}" text-anchor="middle" fill="${txtCol}" font-size="11" font-weight="600">${yTitle}</text>`;

  const ty = sy(threshold).toFixed(1);
  out += `<line x1="${padL}" y1="${ty}" x2="${w - padR}" y2="${ty}" stroke="${passCol}" stroke-dasharray="5 4" stroke-width="1.5"/>`;
  out += `<text x="${gateLeft ? padL + 6 : w - padR - 2}" y="${Number(ty) + (gateLeft ? -5 : 12)}" text-anchor="${gateLeft ? 'start' : 'end'}" fill="${passCol}" font-size="10.5" font-weight="600">Gate ${threshold.toFixed(2)}</text>`;

  xLabels.forEach((lbl, i) => {
    const x = sx(i).toFixed(1);
    if (categoricalTicks) {
      out += `<line x1="${x}" y1="${padT + ch}" x2="${x}" y2="${padT + ch + 4}" stroke="${txtCol}" stroke-width="1.4"/>`;
    }
    out += `<text x="${x}" y="${padT + ch + 16}" text-anchor="middle" fill="${txtCol}" font-size="11">${lbl}</text>`;
  });
  out += `<text x="${padL + cw / 2}" y="${h - 4}" text-anchor="middle" fill="${txtCol}" font-size="11" font-weight="600">${xTitle}</text>`;

  series.forEach((s) => {
    const pts = s.points.map((p, i) => p.val === null ? null : `${sx(i).toFixed(1)},${sy(p.val).toFixed(1)}`).filter(Boolean);
    out += `<polyline fill="none" stroke="${s.color}" stroke-width="${s.width || 2.2}" ${s.dashed ? 'stroke-dasharray="5 4"' : ''} points="${pts.join(' ')}"/>`;
    s.points.forEach((p, i) => {
      if (p.val === null) return;
      out += `<circle class="svg-pt" cx="${sx(i).toFixed(1)}" cy="${sy(p.val).toFixed(1)}" r="4.5" fill="${s.color}" data-tip="${encodeURIComponent(formatTip(s, p))}"/>`;
    });
  });

  for (const dl of directLabels) {
    out += `<text x="${sx(dl.xi).toFixed(1)}" y="${(sy(dl.y) + (dl.dy || 0)).toFixed(1)}" text-anchor="${dl.anchor || 'middle'}" fill="${dl.color}" font-size="10.5" font-weight="600">${dl.text}</text>`;
  }
  return out + '</svg>';
}

function attachSvgTips(container, tipId) {
  const tipEl = document.getElementById(tipId);
  container.querySelectorAll('.svg-pt').forEach((pt) => {
    pt.addEventListener('mouseenter', () => { tipEl.textContent = decodeURIComponent(pt.dataset.tip); });
  });
}

function renderHnswSvg(sift, unif, isLight) {
  const hnswCol = isLight ? '#945B00' : '#E69F00';
  const unifCol = isLight ? '#7A4B00' : '#D99B26';
  const series = [
    { label: 'HNSW · SIFT1M 100k (solid)', color: hnswCol, dashed: false, width: 2.5, points: sift.rows.map((r) => ({ val: r.tieRecall, row: r, src: sift })) },
    { label: 'HNSW · Uniform 128d fail (dashed)', color: unifCol, dashed: true, width: 2.0, points: unif.rows.map((r) => ({ val: r.tieRecall, row: r, src: unif })) }
  ];
  renderLegend('hnsw-legend', series);
  const box = document.getElementById('chart-hnsw');
  box.innerHTML = svgLineChart({
    w: 520, h: 240, xLabels: ['ef=16', '32', '64', '128', '256'], xTitle: 'efSearch', yTitle: 'Recall@10',
    threshold: 0.95, gateLeft: false, categoricalTicks: false, isLight, series,
    directLabels: [
      { xi: 2.2, y: 0.85, dy: 0, text: 'SIFT1M 100k (solid)', color: hnswCol },
      { xi: 2.35, y: 0.25, dy: 0, text: 'Uniform 128d (dashed)', color: unifCol }
    ],
    formatTip: (s, p) => `${s.label} ef=${p.row.ef}: Recall@10 ${p.row.tieRecall.toFixed(4)} · ${Number(p.row.qps).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })} QPS (${p.row.speedup}x Flat) [${p.src.commit}]`
  });
  attachSvgTips(box, 'hnsw-chart-tip');
}

function renderPqSvg(sweep, isLight) {
  const c32 = isLight ? '#C46DA0' : '#F0B5D7';
  const c16 = isLight ? '#993D70' : '#D17FAE';
  const c8 = isLight ? '#7A2857' : '#B56594';
  const rs = [0, 10, 50, 100, 200];
  const byM = (mPq) => rs.map((rVal) => ({ val: sweep.rows.find((x) => x.mPq === mPq && x.r === rVal).plainRecall, row: sweep.rows.find((x) => x.mPq === mPq && x.r === rVal) }));
  const series = [
    { label: 'PQ · 32 subvectors', color: c32, dashed: false, width: 2.2, points: byM(32) },
    { label: 'PQ · 16 subvectors (gate M_pq=16)', color: c16, dashed: false, width: 2.6, points: byM(16) },
    { label: 'PQ · 8 subvectors (dashed)', color: c8, dashed: true, width: 2.1, points: byM(8) }
  ];
  renderLegend('pq-legend', series);
  const box = document.getElementById('chart-pq');
  box.innerHTML = svgLineChart({
    w: 520, h: 240, xLabels: ['R=0', '10', '50', '100', '200'], xTitle: 'Shortlist R (categorical steps, non-linear)', yTitle: 'Recall@10',
    threshold: 0.90, gateLeft: true, categoricalTicks: true, isLight, series,
    directLabels: [
      { xi: 0.5, y: 0.7655, dy: -6, text: '32 subvectors', color: c32 },
      { xi: 0.5, y: 0.6256, dy: -6, text: '16 subvectors', color: c16 },
      { xi: 0.5, y: 0.4139, dy: -6, text: '8 subvectors', color: c8 }
    ],
    formatTip: (s, p) => `${s.label} R=${p.row.r} (${p.row.mode}): Recall@10 ${p.row.plainRecall.toFixed(4)} · ${p.row.qps.toFixed(1)} QPS (${p.row.speedup}x vs 156.3 Flat)`
  });
  attachSvgTips(box, 'pq-chart-tip');
}

function renderStorageSection(wal, seg) {
  const items = [
    { label: 'Stage 4b: Whole-log 100k open (warm cache)', val: `${seg.wholeLogOpenMsMean.toFixed(1)} ± ${seg.wholeLogOpenMsSd.toFixed(1)} ms`, pct: 100, cls: 'bar-neutral-strong' },
    { label: 'Stage 4b: Checkpointed 90k seg + 10k WAL open', val: `${seg.checkpointedOpenMsMean.toFixed(1)} ± ${seg.checkpointedOpenMsSd.toFixed(1)} ms`, pct: (seg.checkpointedOpenMsMean / seg.wholeLogOpenMsMean) * 100, cls: 'bar-neutral-mid' },
    { label: 'Stage 4b: CRC32 verify over 52.00 MB segment', val: `${seg.crcVerifyMsMean.toFixed(1)} ± ${seg.crcVerifyMsSd.toFixed(1)} ms`, pct: (seg.crcVerifyMsMean / seg.wholeLogOpenMsMean) * 100, cls: 'bar-neutral-soft' }
  ];
  document.getElementById('bench-storage-bars').innerHTML = items.map((it) => `
    <div class="bar-row">
      <div class="bar-meta"><span>${it.label}</span><strong class="tnum">${it.val}</strong></div>
      <div class="bar-track"><div class="bar-fill ${it.cls}" style="width:${Math.max(2, Math.min(100, it.pct)).toFixed(1)}%"></div></div>
    </div>`).join('');

  const segRows = seg.cleanSegmentSearch.map((s) => `<tr><td>${s.segments}</td><td class="tnum">${s.meanMs.toFixed(2)} ms</td></tr>`).join('');
  document.getElementById('bench-stage4-tables').innerHTML = `
    <div><h3>Stage 4a WAL Throughput (dim=128)</h3>
      <div class="table-wrap" tabindex="0"><table><thead><tr><th>Mode</th><th>Measured Rate</th></tr></thead><tbody>
        <tr><td>syncOnAppend = true</td><td class="tnum">${Number(wal.syncOnAppendOpsPerSecMean).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })} ops/s</td></tr>
        <tr><td>syncOnAppend = false (range, 3 JVMs)</td><td class="tnum">${Number(wal.unsyncedOpsPerSecMin).toLocaleString('en-US')} – ${Number(wal.unsyncedOpsPerSecMax).toLocaleString('en-US')} ops/s</td></tr>
      </tbody></table></div></div>
    <div><h3>Stage 4b Clean Segment Search Latency</h3>
      <div class="table-wrap" tabindex="0"><table><thead><tr><th>Segments</th><th>Mean Query Time</th></tr></thead><tbody>${segRows}</tbody></table></div></div>`;
}

function renderRawTables(data) {
  const fQps = (v) => Number(v).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
  const s1Rows = data.stage1.rows.map((r) => `<tr><td>${r.scenario}</td><td>${r.meanAMs.toFixed(3)}</td><td>${r.meanBMs.toFixed(3)}</td><td>${r.deltaPct > 0 ? '+' : ''}${r.deltaPct}%</td><td>${r.verdict}</td></tr>`).join('');
  const s2Rows = data.stage2SiftTrackA.rows.map((r, i) => `<tr><td>${r.ef}</td><td>${r.tieRecall.toFixed(4)}</td><td>${fQps(r.qps)} (${r.speedup}x)</td><td>${data.stage2UniformGate.rows[i].tieRecall.toFixed(4)} (${data.stage2UniformGate.rows[i].speedup}x)</td></tr>`).join('');
  const s3Rows = data.stage3PqSweep.rows.map((r) => `<tr><td>${r.mPq}</td><td>${r.r}</td><td>${r.mode}</td><td>${r.plainRecall.toFixed(4)}</td><td>${fQps(r.qps)} (${r.speedup}x)</td></tr>`).join('');
  document.getElementById('bench-raw-tables').innerHTML = `
    <div class="panel-card"><h3>Stage 1 WP3 A/B (<code>${data.stage1.source}</code>, <code>${data.stage1.commit}</code>)</h3><p class="card-sub">${data.stage1.scope}</p>
      <div class="table-wrap" tabindex="0"><table><thead><tr><th>Scenario</th><th>Mean A (ms)</th><th>Mean B (ms)</th><th>Delta</th><th>Gate</th></tr></thead><tbody>${s1Rows}</tbody></table></div></div>
    <div class="panel-card"><h3>Stage 2 SIFT 100k vs Uniform (<code>${data.stage2SiftTrackA.commit}</code> / <code>${data.stage2UniformGate.commit}</code>)</h3><p class="card-sub">${data.stage2SiftTrackA.scope}</p>
      <div class="table-wrap" tabindex="0"><table><thead><tr><th>efSearch</th><th>SIFT Recall</th><th>SIFT QPS</th><th>Uniform Recall (Speedup)</th></tr></thead><tbody>${s2Rows}</tbody></table></div></div>
    <div class="panel-card"><h3>Stage 3 PQ Parameter Sweep (<code>${data.stage3PqSweep.source}</code>, <code>${data.stage3PqSweep.commit}</code>)</h3><p class="card-sub">${data.stage3PqSweep.scope}</p>
      <div class="table-wrap" tabindex="0"><table><thead><tr><th>M_pq</th><th>R</th><th>Mode</th><th>Plain Recall</th><th>QPS (Speedup)</th></tr></thead><tbody>${s3Rows}</tbody></table></div></div>`;
}
