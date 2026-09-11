// asciinema v2 cast 回放器：解析 cast JSON lines，按时间轴写入 xterm（F4.3）
import { el, registerModal } from './ui.js';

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
  let closed = false; // v0.6.1：弹窗已关闭（term 已 dispose），迟到回调与定时器一律丢弃

  const wrap = el('div', { class: 'player-wrap' }, el('div', { id: 'player-term' }));
  const m = el('div');
  m.className = 'modal-overlay';
  // v0.6.11：登记进弹窗注册表——视图切换/会话失效时 closeAllModals() 能真正停止回放；
  // close 必须是完整清理的 stop（原先只 remove DOM，定时器与终端会残留继续播放）
  const unregister = registerModal({ close: () => stop() });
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
    closed = true;
    playing = false;
    if (timer) clearTimeout(timer);
    term.dispose();
    m.remove();
    unregister();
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
    if (closed || !playing) return; // v0.6.1：关闭后不再向已 dispose 的终端写入/复活定时器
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
    // v0.6.4：长空档封顶跳过（对齐 asciinema 播放器的 idle limit）——录制中操作员挂机
    // 半小时就有半小时的事件空档，照实等待的话 8x 倍速也要对着黑屏干等几分钟。
    // 超过 2s 的等待直接把时间轴推进到下一事件（时间标签同步前跳，反映真实播放位置）。
    let wait = Math.max((events[idx][0] - playedUpTo) / speed * 1000, 8);
    if (wait > 2000) {
      playedUpTo = events[idx][0];
      wait = 8;
    }
    timer = setTimeout(schedule, wait);
  }

  // 拉取并解析 cast
  fetch(`/api/sessions/${sessionId}/recording`)
    .then(r => {
      if (r.status === 401) { // v0.6.4：会话过期走全局登出流程，与 api.js 行为一致
        window.dispatchEvent(new CustomEvent('app:unauthorized'));
        throw new Error('登录已过期');
      }
      if (!r.ok) throw new Error('无法获取录制');
      return r.text();
    })
    .then(text => {
      if (closed) return; // 加载期间弹窗已关闭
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
      if (closed) return;
      term.writeln(`\x1b[31m加载录制失败：${e.message}\x1b[0m`);
      pause();
    });
}
