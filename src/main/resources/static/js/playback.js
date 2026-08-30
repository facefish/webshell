// asciinema v2 cast 回放器：解析 cast JSON lines，按时间轴写入 xterm（F4.3）
import { el } from './ui.js';

export function openPlayback(sessionId, title) {
  const term = new window.Terminal({
    fontSize: 13,
    theme: { background: '#0b0f14' },
    scrollback: 5000,
    disableStdin: true,
  });
  const fit = new window.FitAddon.FitAddon();
  term.loadAddon(fit);

  const timeLabel = el('span', {}, '00:00 / 00:00');
  const playBtn = el('button', { class: 'btn btn-sm' }, '⏸ 暂停');
  const speedSel = el('select', { class: 'inp' },
    el('option', { value: 1 }, '1x'),
    el('option', { value: 2 }, '2x'),
    el('option', { value: 4 }, '4x'),
    el('option', { value: 8 }, '8x'));

  let events = [];
  let idx = 0;
  let playing = true;
  let speed = 1;
  let timer = null;
  let lastRealTime = 0;
  let playedUpTo = 0; // 已播放到的 cast 时间（秒）

  const wrap = el('div', { class: 'player-wrap' }, el('div', { id: 'player-term' }));
  const m = el('div');
  const modalObj = { close: () => m.remove() };
  m.className = 'modal-overlay';
  const box = el('div', { class: 'modal wide' });
  box.append(
    el('div', { class: 'modal-head' }, `回放：${title}`, el('span', { class: 'x', onclick: () => stop() }, '×')),
    el('div', { class: 'modal-body' },
      wrap,
      el('div', { class: 'player-controls' },
        playBtn,
        el('button', { class: 'btn btn-sm', onclick: () => restart() }, '⟲ 重播'),
        speedSel,
        el('div', { class: 'spacer', style: { flex: 1 } }),
        timeLabel)),
  );
  m.append(box);
  document.getElementById('modal-root').append(m);
  m.addEventListener('mousedown', e => { if (e.target === m) stop(); });

  term.open(wrap);
  setTimeout(() => { try { fit.fit(); } catch { /* */ } }, 50);

  function fmt(s) {
    const mm = String(Math.floor(s / 60)).padStart(2, '0');
    const ss = String(Math.floor(s % 60)).padStart(2, '0');
    return `${mm}:${ss}`;
  }

  function updateLabel() {
    const total = events.length ? events[events.length - 1][0] : 0;
    timeLabel.textContent = `${fmt(playedUpTo)} / ${fmt(total)}`;
  }

  function stop() {
    playing = false;
    if (timer) clearTimeout(timer);
    term.dispose();
    m.remove();
  }

  function restart() {
    idx = 0;
    playedUpTo = 0;
    term.reset();
    play();
  }

  function pause() {
    playing = false;
    if (timer) clearTimeout(timer);
    playBtn.textContent = '▶ 播放';
  }

  function play() {
    playing = true;
    playBtn.textContent = '⏸ 暂停';
    lastRealTime = performance.now();
    schedule();
  }

  playBtn.addEventListener('click', () => playing ? pause() : play());
  speedSel.addEventListener('change', () => { speed = parseFloat(speedSel.value); });

  function schedule() {
    if (!playing) return;
    if (idx >= events.length) { pause(); return; }
    const now = performance.now();
    playedUpTo += (now - lastRealTime) / 1000 * speed;
    lastRealTime = now;
    // 推进所有已到达时间点的事件
    while (idx < events.length && events[idx][0] <= playedUpTo) {
      const [, code, data] = events[idx++];
      if (code === 'o') term.write(data);
      else if (code === 'r') {
        const match = /(\d+)x(\d+)/.exec(data);
        if (match) { try { term.resize(parseInt(match[1]), parseInt(match[2])); } catch { /* */ } }
      }
    }
    updateLabel();
    if (idx >= events.length) { pause(); return; }
    const wait = Math.max((events[idx][0] - playedUpTo) / speed * 1000, 8);
    timer = setTimeout(schedule, wait);
  }

  // 拉取并解析 cast
  fetch(`/api/sessions/${sessionId}/recording`)
    .then(r => {
      if (!r.ok) throw new Error('无法获取录制');
      return r.text();
    })
    .then(text => {
      events = [];
      for (const line of text.split('\n')) {
        const t = line.trim();
        if (!t) continue;
        try {
          const evt = JSON.parse(t);
          if (Array.isArray(evt) && typeof evt[0] === 'number') events.push(evt);
        } catch { /* 忽略坏行 */ }
      }
      if (!events.length) { term.writeln('\x1b[90m（录制为空）\x1b[0m'); pause(); return; }
      updateLabel();
      play();
    })
    .catch(e => {
      term.writeln(`\x1b[31m加载录制失败：${e.message}\x1b[0m`);
      pause();
    });
}
