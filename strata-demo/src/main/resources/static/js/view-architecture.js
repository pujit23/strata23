let archRendered = false;

// Ordered top-to-bottom visually: highest persistence layer at the top, lowest kernel substrate at the bottom.
const STACK_LAYERS = [
  ['Sealed Segments (SegmentedDurableIndex)', 'SHIPPED · FLAT-ONLY', 'Immutable mmap .seg files, per-segment dead-slot BitSets, and atomic MANIFEST checkpoints (FlatIndex mutations only).'],
  ['Write-Ahead Log (WalWriter / WalRecovery)', 'SHIPPED · DURABLE', 'Append-only v2 binary log with LSN continuity, IEEE CRC32 per record, single-writer FileLock, and torn-tail truncation.'],
  ['ProductQuantizer / PqFlatIndex', 'SHIPPED · INSERT-ONLY', '8-bit PQ (M subvectors, k-means++) zero-alloc ADC byte-table scan + optional exact top-R re-rank; non-durable.'],
  ['HnswIndex', 'SHIPPED · INSERT-ONLY', 'Multi-layer proximity graph over off-heap Arena vectors and on-heap primitive adjacency; non-durable, no delete.'],
  ['FlatIndex', 'SHIPPED · EXACT', 'Contiguous 64B-aligned off-heap Arena vector store with swap-remove delete and baseline recall oracle.'],
  ['Distance Kernels (VectorDistance / ScalarDistance)', 'SHIPPED · EXACT', 'SIMD L2², Cosine & Dot over MemorySegments (256-bit local AVX2, 512-bit CI) + scalar reference substrate.']
];

export function initArchitectureView() {
  if (archRendered) return;
  archRendered = true;
  const root = document.getElementById('view-architecture');
  root.className = 'view-panel view-stack';
  root.innerHTML = `
    <div class="callout-banner">
      <div><strong>Architectural boundary:</strong> Single-node Java 25 engine (off-heap FFM <code>MemorySegment</code> + Vector API SIMD) with zero external vector libraries, zero distributed consensus, and strict module layering.</div>
    </div>
    <article class="panel-card">
      <header class="card-head">
        <div>
          <h2>STRATA Core &amp; Storage Stack (Stages 1&ndash;4b shipped, Stage 5 in progress)</h2>
          <p class="card-sub">Verified 303 tests (252 <code>strata-core</code> + 32 <code>strata-storage</code> + 19 <code>strata-demo</code>; 0 failures) at commit <code>d310dda</code> (+ uncommitted WP4 UI edits). Deepest layer sits at the bottom.</p>
        </div>
        <span class="badge badge-kind-docs"><span class="b-box" aria-hidden="true"></span>DOCS</span>
      </header>
      <div class="strata-stack">
        ${STACK_LAYERS.map(([name, chip, job], idx) => `
          <div class="stack-layer layer-${idx}">
            <strong>${name}</strong>
            <span class="badge badge-kind-docs">${chip}</span>
            <span>${job}</span>
          </div>`).join('')}
      </div>
    </article>
    <div class="bench-grid">
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Explicitly Not Built Yet</h2>
            <p class="card-sub">Out of scope through Stage 5; future candidates are never shown as shipped.</p>
          </div>
        </header>
        <ul class="simple-list">
          <li><strong>Typed metadata filters &amp; cost-based query planner</strong> &mdash; metadata storage and filtered HNSW planning do not exist yet.</li>
          <li><strong>Segment compaction / merging</strong> &mdash; sealed segments accumulate linearly; deleted slots stay on disk until compacted.</li>
          <li><strong>Concurrent readers &amp; epoch reclamation</strong> &mdash; indexes are single-owner (dashboard serializes reads via isolated single-thread executors).</li>
          <li><strong>Durable HNSW &amp; PQ indexes</strong> &mdash; only <code>FlatIndex</code> mutations persist via WAL + sealed segments.</li>
          <li><strong>IVF coarse quantizer &amp; PQ Cosine</strong> &mdash; PQ scans every code vector linearly and rejects <code>COSINE</code>.</li>
        </ul>
      </article>
      <article class="panel-card">
        <header class="card-head"><h2>Known Limitations (Synced with <code>docs/DESIGN.md</code>)</h2></header>
        <ul class="simple-list">
          <li><strong>Stage 2 HNSW uniform-random gate FAIL:</strong> reaches only <code>0.6712</code> recall@10 (<code>4.22x</code>) on 128d uniform noise; passed SIFT1M 100k prefix narrowly at <code>ef=32</code> (<code>0.9528</code>).</li>
          <li><strong>HNSW duplicate-vector limitation:</strong> >M0+1 identical vectors become mostly unreachable under strict Algorithm 4 without pruned backup links.</li>
          <li><strong>PQ memory vs recall tradeoff:</strong> <code>32x</code> compression covers the byte codes only; keeping raw vectors for re-ranking does not cut total RAM, while codes-only drops to <code>0.6256</code> recall on the Stage 3 1,000-query sweep (vs <code>0.6410</code> on the first 100 live queries in Memory &amp; PQ).</li>
          <li><strong>Scalar PQ k-means speed:</strong> ~3&ndash;4 min for 100k 128d training vectors on this laptop; validation limited to SIFT1M 100k prefix.</li>
          <li><strong>Segment map heap cost:</strong> <code>liveSegMap</code> retains ~<code>101.8 B/ID</code> on Java heap (~<code>9.71 MiB</code> at 100k; 1M figure is arithmetic extrapolation).</li>
          <li><strong>Durability limits:</strong> Single-laptop timings; process kills do not simulate OS crash or power loss; directory fsync is not available on Windows.</li>
        </ul>
      </article>
    </div>`;
}
