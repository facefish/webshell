// 轻量 UI 工具：DOM 构建 / 弹窗 / Toast / 确认框 / 格式化
export function el(tag, attrs = {}, ...children) {
  const node = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) {
    if (v === false) continue; // boolean 属性传 false 不应渲染（如 checked=false 会被 presence 误判为勾选）
    if (k === 'class') node.className = v;
    else if (k === 'style' && typeof v === 'object') Object.assign(node.style, v);
    else if (k.startsWith('on') && typeof v === 'function') node.addEventListener(k.slice(2), v);
    else if (k === 'html') node.innerHTML = v;
    else if (v !== null && v !== undefined) node.setAttribute(k, v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined) continue;
    node.append(c.nodeType ? c : document.createTextNode(String(c)));
  }
  return node;
}

export function esc(s) {
  return String(s ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}

export function toast(msg, type = 'info', ms = 3200) {
  const root = document.getElementById('toast-root');
  const t = el('div', { class: `toast ${type}` }, msg);
  root.append(t);
  setTimeout(() => t.remove(), ms);
}

export function modal({ title, body, footer, wide = false, onClose }) {
  const overlay = el('div', { class: 'modal-overlay' });
  const box = el('div', { class: `modal${wide ? ' wide' : ''}` });
  const closeBtn = el('span', { class: 'x', onclick: close }, '×');
  const m = {
    box,
    close: () => { overlay.remove(); onClose && onClose(); },
  };
  function close(e) { if (e && e.target !== overlay && e.type !== 'click') return; m.close(); }
  box.append(
    el('div', { class: 'modal-head' }, title, closeBtn),
    el('div', { class: 'modal-body' }, body),
  );
  if (footer) box.append(el('div', { class: 'modal-foot' }, footer));
  overlay.append(box);
  overlay.addEventListener('mousedown', e => { if (e.target === overlay) m.close(); });
  document.getElementById('modal-root').append(overlay);
  return m;
}

export function confirmDialog(title, message, danger = false) {
  return new Promise(resolve => {
    const m = modal({
      title,
      body: el('p', { style: { margin: 0 } }, message),
      footer: [
        el('button', { class: 'btn', onclick: () => { m.close(); resolve(false); } }, '取消'),
        el('button', {
          class: `btn ${danger ? 'btn-danger' : 'btn-primary'}`,
          onclick: () => { m.close(); resolve(true); },
        }, '确定'),
      ],
      onClose: () => resolve(false),
    });
  });
}

export function fmtTime(iso) {
  if (!iso) return '-';
  try {
    const d = new Date(iso);
    const p = n => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
  } catch { return iso; }
}

export function fmtDuration(ms) {
  if (ms === null || ms === undefined) return '-';
  if (ms < 1000) return `${ms}ms`;
  if (ms < 60000) return `${(ms / 1000).toFixed(1)}s`;
  return `${Math.floor(ms / 60000)}m${Math.floor((ms % 60000) / 1000)}s`;
}

export const STATUS_BADGE = {
  SUCCESS: ['green', '成功'], FAILED: ['red', '失败'], TIMEOUT: ['yellow', '超时'],
  PENDING: ['gray', '等待'], RUNNING: ['blue', '执行中'],
  FINISHED: ['green', '全部成功'], PARTIAL: ['yellow', '部分失败'], REJECTED: ['red', '已拒绝'],
};

export function statusBadge(status) {
  const [cls, label] = STATUS_BADGE[status] || ['gray', status];
  return el('span', { class: `badge ${cls}` }, label);
}
