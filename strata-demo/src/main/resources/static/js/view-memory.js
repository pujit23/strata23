let renderedStats = false;

export async function initMemoryView({ apiGet, getLastStatus }) {
  if (renderedStats) return;
  const root = document.getElementById('view-memory');
  root.className = 'view-panel view-stack';
  try {
    const s = await apiGet('/api/stats');
    renderedStats = true;
    renderMemory(root, s);
  } catch (err) {
    if (err.isNetwork) {
      renderErrorBanner(root, apiGet, getLastStatus, 'Server unreachable',
        'Could not connect to the local demo server. Confirm strata-demo is running on this host and port, then click Retry.', true);
      return;
    }
    let st = getLastStatus ? getLastStatus() : null;
    try { st = await apiGet('/api/status'); } catch (_) {}
    if (err.status === 503 || (st && !st.ready && st.phase !== 'FAILED')) {
      const phase = st ? st.phase : 'STARTING';
      const elapsed = st ? `${(st.phaseElapsedMs / 1000).toFixed(1)}s` : '—';
      renderErrorBanner(root, apiGet, getLastStatus, 'Engine still loading',
        `Current phase: ${phase} (${elapsed} elapsed). Memory & PQ accounting loads as soon as engine startup reaches READY.`, false);
      return;
    }
    renderErrorBanner(root, apiGet, getLastStatus, `Memory endpoint error (HTTP ${err.status || '?'})`, err.message, true);
  }
}

function renderErrorBanner(root, apiGet, getLastStatus, heading, detail, isError) {
  root.innerHTML = `
    <div class="callout-banner ${isError ? 'is-error' : ''}">
      <div><strong>${heading}:</strong> ${detail}</div>
      <button id="btn-memory-retry" type="button" class="btn-secondary">Retry</button>
    </div>`;
  document.getElementById('btn-memory-retry').addEventListener('click', () => initMemoryView({ apiGet, getLastStatus }));
}

function fmtMiB(bytes) {
  return `${(bytes / (1024 * 1024)).toFixed(2)} MiB (${Number(bytes).toLocaleString('en-US')} B)`;
}

function renderMemory(root, s) {
  const maxBytes = Math.max(1, s.pqOriginalsTotalBytes, s.flatStoredBytes);
  const ratioCodeOnly = (s.flatStoredBytes / Math.max(1, s.pqStoredCodeBytes)).toFixed(2);
  const bars = [
    { label: 'FlatIndex stored vectors (size * dim * 4)', bytes: s.flatStoredBytes, cls: 'bar-flat' },
    { label: 'HnswIndex raw stored vectors (off-heap Arena)', bytes: s.hnswRawStoredBytes, cls: 'bar-hnsw' },
    { label: 'PqFlatIndex (keepOriginals=true total: raw + codes + codebook)', bytes: s.pqOriginalsTotalBytes, cls: 'bar-pq' },
    { label: 'PqFlatIndex stored PQ codes (16 B/vec)', bytes: s.pqStoredCodeBytes, cls: 'bar-pq' },
    { label: 'PqFlatIndex allocated code buffer (allocatedCodeBytes)', bytes: s.pqAllocCodeBytes, cls: 'bar-neutral' },
    { label: 'ProductQuantizer codebook (256 * dim * 4)', bytes: s.pqCodebookBytes, cls: 'bar-neutral' }
  ];

  root.innerHTML = `
    <div class="callout-banner">
      <div><strong>Compression honesty note:</strong> 32x compression applies to the code store only; with originals kept for re-ranking, total memory is not reduced, and codes-only recall is much lower.</div>
    </div>
    <div class="bench-grid">
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Live Off-Heap Byte Footprint (${Number(s.n).toLocaleString('en-US')} vectors, ${s.dim}d)</h2>
            <p class="card-sub">Code-store ratio: <strong>${ratioCodeOnly}x</strong> vs raw floats (${s.quickMode ? 'Quick rehearsal 20k train' : `Trained on ${Number(s.trainSize).toLocaleString('en-US')} learn vectors`})</p>
          </div>
          <span class="badge badge-kind-live"><span class="b-dot" aria-hidden="true"></span>LIVE</span>
        </header>
        <div class="storage-bars">
          ${bars.map((b) => `
            <div class="bar-row">
              <div class="bar-meta"><span>${b.label}</span><strong class="tnum">${fmtMiB(b.bytes)}</strong></div>
              <div class="bar-track"><div class="bar-fill ${b.cls}" style="width:${Math.max(1.5, (b.bytes / maxBytes) * 100).toFixed(1)}%"></div></div>
            </div>`).join('')}
        </div>
        <p class="chart-note">FlatIndex, HnswIndex, and PQ raw-original allocation capacities and HNSW on-heap adjacency bytes have no public size accessors and are omitted.</p>
      </article>
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Live ${s.evalQueries}-Query Recall@10: Codes-Only vs Re-Ranked PQ</h2>
            <p class="card-sub">Measured at startup over first ${s.evalQueries} SIFT queries (<code>sift_query[0..${s.evalQueries - 1}]</code>) vs exact FlatIndex (M_pq=16, R=100)</p>
          </div>
          <span class="badge badge-kind-live"><span class="b-dot" aria-hidden="true"></span>LIVE (${s.evalQueries} QUERIES)</span>
        </header>
        <div class="storage-bars">
          <div class="bar-row">
            <div class="bar-meta"><span>FlatIndex exact reference (query set: first ${s.evalQueries} SIFT)</span><strong class="tnum">1.0000</strong></div>
            <div class="bar-track"><div class="bar-fill bar-flat" style="width:100%"></div></div>
          </div>
          <div class="bar-row">
            <div class="bar-meta"><span>Re-ranked PQ (keepOriginals=true, R=100)</span><strong class="tnum">${s.pqRerankRecall.toFixed(4)}</strong></div>
            <div class="bar-track"><div class="bar-fill bar-pq" style="width:${(s.pqRerankRecall * 100).toFixed(1)}%"></div></div>
          </div>
          <div class="bar-row">
            <div class="bar-meta"><span>Codes-only PQ (keepOriginals=false, R=0, ADC only)</span><strong class="tnum">${s.pqCodesOnlyRecall.toFixed(4)}</strong></div>
            <div class="bar-track"><div class="bar-fill bar-pq-soft" style="width:${(s.pqCodesOnlyRecall * 100).toFixed(1)}%"></div></div>
          </div>
        </div>
        <p class="chart-note">Startup live measurement on first ${s.evalQueries} SIFT queries (codes-only encode time <strong class="tnum">${s.codesOnlyEncodeMs.toFixed(1)} ms</strong> for ${Number(s.n).toLocaleString('en-US')} vectors). The Stage 3 offline 1,000-query sweep measured <strong>0.6256</strong> codes-only and <strong>0.9909</strong> at R=100 (<code>benchmarks/results/stage3-pq.md</code>).</p>
      </article>
    </div>`;
}
