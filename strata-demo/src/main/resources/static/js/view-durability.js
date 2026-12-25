const SEAL_STEPS = [
  ['S0 WAL sync', 'Sync active WAL (W1) via FileChannel.force(true) up to checkpointLsn = K.'],
  ['S1 Write seg.tmp', 'Stream active FlatIndex entries, pendingDeletes tombstones, and CRC32 trailer into seg-NNNNNN.seg.tmp.'],
  ['S2 Force & close seg.tmp', 'Call force(true) and close seg-NNNNNN.seg.tmp so the temp segment is durable on disk before rename.'],
  ['S3 Rename seg + dir fsync', 'Atomic rename seg.tmp -> seg-NNNNNN.seg, fsync directory (directory fsync is not available on Windows), and mmap+CRC32 verify.'],
  ['S4 MANIFEST.tmp + force', 'Encode next MANIFEST (generation G+1, ckpt K, activeWal = W2) into MANIFEST.tmp and force(true).'],
  ['S5 MANIFEST commit', 'Atomic rename MANIFEST.tmp -> MANIFEST + dir fsync (COMMIT POINT; directory fsync is not available on Windows).'],
  ['S6 Create new log (W2)', 'Create and force new empty v2 WAL W2 (firstLsn = K+1) + dir fsync.'],
  ['S7 Close & unlink W1', 'Close old WAL W1, delete W1 from disk, and fsync directory (directory fsync is not available on Windows).'],
  ['S8 Swap in-memory state', 'Construct fresh empty FlatIndex and atomically swap sealedSegments, liveSegMap, wal, and manifest in memory.']
];

let ctx = null;
let pollHandle = null;
let inAction = false;
let lastLabState = { active: false, busy: false };

function plainLabMessage(raw) {
  if (!raw || raw === 'idle') return 'Lab inactive.';
  if (raw === 'start') return 'Lab started in a fresh throwaway %TEMP% directory.';
  if (raw === 'seal') return 'Manual seal completed — flushed active entries into a sealed segment.';
  let m;
  if ((m = /^add\((\d+)\)$/.exec(raw))) return `Added ${Number(m[1]).toLocaleString('en-US')} SIFT vectors to the active WAL.`;
  if ((m = /^delete\((\d+)\)$/.exec(raw))) return `Deleted ${Number(m[1]).toLocaleString('en-US')} vectors (tombstones logged).`;
  if ((m = /^torn\((\d+)B->cut=(\d+)B\)$/.exec(raw))) return `Simulated torn write (${m[1]} garbage bytes appended); reopened and trimmed ${m[2]} B torn tail.`;
  if ((m = /^kill\(targetAck=(\d+)\)$/.exec(raw))) return `Spawned child writer with autoSealOps=4 (each 4-op cycle adds 3, deletes 1, and auto-seals), stopping after ${m[1]} ACKs.`;
  if ((m = /^killRecover\(acked=(\d+),recovered=(\d+)\)$/.exec(raw))) return `Writer killed. ${m[1]} writes acknowledged, ${m[2]} recovered (child ran with autoSealOps=4, creating auto-seals every 4 ops and +2 net vectors per 4-op cycle).`;
  return raw;
}

export async function initDurabilityView({ apiGet, token }) {
  const root = document.getElementById('view-durability');
  if (ctx) {
    refreshState();
    return;
  }
  ctx = { apiGet, token };
  root.className = 'view-panel view-stack';
  root.innerHTML = `
    <div class="callout-banner">
      <div><strong>Scope &amp; durability honesty:</strong> A killed process is not a power cut. These tests cannot prove survival of power loss (OS page cache &amp; SSD firmware flush behavior are outside user-space process kill tests).</div>
    </div>
    <div class="controls-bar">
      <button type="button" class="btn-secondary lab-btn lab-start" data-act="/api/lab/start">Start lab</button>
      <button type="button" class="btn-secondary lab-btn lab-needs-active" data-act="/api/lab/add?count=100" disabled>Add 100 SIFT vectors</button>
      <button type="button" class="btn-secondary lab-btn lab-needs-active" data-act="/api/lab/delete?count=10" disabled>Delete 10 vectors</button>
      <button type="button" class="btn-secondary lab-btn lab-needs-active" data-act="/api/lab/seal" disabled>Seal now</button>
      <button type="button" class="btn-secondary lab-btn lab-needs-active" data-act="/api/lab/kill?autoSealOps=4" disabled>Kill writer &amp; recover</button>
      <button type="button" class="btn-secondary lab-btn lab-needs-active" data-act="/api/lab/torn?bytes=12" disabled title="Closes WAL, appends 12 partial garbage bytes, reopens and measures tornTailBytesCut">Simulate a torn write <span class="badge">SIMULATED</span></button>
      <button type="button" class="btn-secondary lab-btn lab-needs-active" data-act="/api/lab/reset" disabled>Reset lab</button>
      <p id="lab-action-msg" class="search-status" role="status" aria-live="polite">Click Start lab to enable lab actions.</p>
    </div>
    <div class="bench-grid">
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Live Lab Telemetry (<code>SegmentedDurableIndex</code> in <code>%TEMP%</code>)</h2>
            <p id="lab-dir-label" class="card-sub">Inactive &mdash; click Start lab to open a throwaway %TEMP% index.</p>
          </div>
          <span id="lab-badge-pill" class="badge badge-kind-live"><span class="b-dot" aria-hidden="true"></span>LIVE</span>
        </header>
        <div class="table-wrap" tabindex="0">
          <table>
            <tbody id="lab-telemetry-body"></tbody>
          </table>
        </div>
        <h3>Recent Lab Operations</h3>
        <ul id="lab-events" class="simple-list"></ul>
        <p class="chart-note">Note: <strong>Kill writer &amp; recover</strong> spawns <code>DemoLabChildMain</code> with <code>autoSealOps=4</code> (3 adds + 1 delete per 4-op cycle = +2 live vectors + 1 automatic seal). After 1 manual seal (90 live) and a 10-ACK kill, the index reaches 3 sealed segments (1 manual + 2 auto-seals at ops 4 &amp; 8) and 96 live vectors (+6 net across 10 recovered ops).</p>
      </article>
      <article class="panel-card">
        <header class="card-head">
          <div>
            <h2>Stage 4b Crash-Safe Seal Protocol (S0&ndash;S8)</h2>
            <p class="card-sub">Matched to <code>SegmentedDurableIndex.seal()</code> &amp; <code>docs/DESIGN.md</code>. Click any step to inspect crash semantics.</p>
          </div>
        </header>
        <div id="seal-stepper" class="stepper-grid"></div>
        <p id="seal-step-desc" class="chart-note"></p>
      </article>
    </div>`;

  root.querySelectorAll('.lab-btn').forEach((btn) => btn.addEventListener('click', () => runLabAction(btn.dataset.act)));
  renderStepper(5);
  await refreshState();
}

function renderStepper(activeIdx) {
  const box = document.getElementById('seal-stepper');
  box.innerHTML = SEAL_STEPS.map(([name], idx) => `
    <button type="button" class="step-btn ${idx === 5 ? 'is-commit' : ''} ${idx === activeIdx ? 'is-selected' : ''}" data-step="${idx}">${name}</button>`).join('');
  document.getElementById('seal-step-desc').textContent = SEAL_STEPS[activeIdx][1];
  box.querySelectorAll('.step-btn').forEach((b) => b.addEventListener('click', () => renderStepper(Number(b.dataset.step))));
}

function syncButtonStates(st) {
  const busy = inAction || Boolean(st.busy);
  const active = Boolean(st.active);
  document.querySelectorAll('#view-durability .lab-start').forEach((b) => { b.disabled = busy || active; });
  document.querySelectorAll('#view-durability .lab-needs-active').forEach((b) => { b.disabled = busy || !active; });
}

async function runLabAction(path) {
  const msg = document.getElementById('lab-action-msg');
  inAction = true;
  syncButtonStates(lastLabState);
  msg.textContent = `Running ${path}…`;
  if (path.includes('/kill')) startFastPoll();
  try {
    const res = await fetch(path, {
      method: 'POST',
      headers: { 'X-Strata-Token': ctx.token, 'Content-Type': 'application/json' },
      body: '{}'
    });
    const st = await res.json();
    if (!res.ok) {
      msg.textContent = `Error ${res.status}: ${st.error || 'Request rejected'}`;
    } else {
      applyLabState(st);
      msg.textContent = plainLabMessage(st.lastOp);
    }
  } catch (err) {
    msg.textContent = `Lab error: ${err.message}`;
  } finally {
    inAction = false;
    stopFastPoll();
    syncButtonStates(lastLabState);
  }
}

function startFastPoll() {
  stopFastPoll();
  pollHandle = window.setInterval(refreshState, 250);
}
function stopFastPoll() {
  if (pollHandle !== null) {
    window.clearInterval(pollHandle);
    pollHandle = null;
  }
}

async function refreshState() {
  if (!ctx) return;
  try {
    const st = await ctx.apiGet('/api/lab/state');
    applyLabState(st);
  } catch (_) {}
}

function applyLabState(st) {
  lastLabState = st;
  const badge = document.getElementById('lab-badge-pill');
  if (!badge) return;
  syncButtonStates(st);
  badge.textContent = st.badge === 'SIMULATED' ? 'SIMULATED' : '● LIVE';
  document.getElementById('lab-dir-label').textContent = st.active
    ? `Temp dir: ${st.tempDirName} · ${plainLabMessage(st.lastOp)}`
    : 'Inactive — click Start lab to open a throwaway %TEMP% index.';

  const rows = [
    ['Phase', st.phase],
    ['Live vectors (size)', Number(st.size).toLocaleString('en-US')],
    ['Sealed segments', String(st.segmentCount)],
    ['Manifest generation', String(st.manifestGeneration)],
    ['Checkpoint LSN', String(st.checkpointLsn)],
    ['Replayed on last open', String(st.openedReplayedRecords)],
    ['Active WAL bytes', `${Number(st.walBytes).toLocaleString('en-US')} B`],
    ['Last torn-tail cut', `${Number(st.tornTailBytesCut).toLocaleString('en-US')} B (${st.badge})`],
    ['Last child kill', `Writer killed: ${st.lastAcked} writes acknowledged, ${st.lastRecoveredOps} recovered`]
  ];
  document.getElementById('lab-telemetry-body').innerHTML = rows.map(([k, v]) => `<tr><th scope="row">${k}</th><td class="tnum">${v}</td></tr>`).join('');
  const evList = document.getElementById('lab-events');
  evList.innerHTML = st.events.length ? st.events.map((e) => `<li>${plainLabMessage(e)}</li>`).join('') : '<li>No lab events yet.</li>';
  if (!inAction && st.error) document.getElementById('lab-action-msg').textContent = `Lab error: ${st.error}`;
}
