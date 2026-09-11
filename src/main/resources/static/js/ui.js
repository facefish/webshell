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

// v0.6.5：共享防抖——搜索输入每键全量重建 DOM 在数据多时卡顿（audit.js 原有同款逻辑提取复用）
// v0.6.11：fn.cancel()——视图销毁时取消挂起中的定时器，防止迟到回调操作已销毁/重建的视图
export function debounce(fn, ms = 300) {
  let timer = null;
  const debounced = (...args) => {
    clearTimeout(timer);
    timer = setTimeout(() => fn(...args), ms);
  };
  debounced.cancel = () => clearTimeout(timer);
  return debounced;
}

export function toast(msg, type = 'info', ms = 3200) {
  const root = document.getElementById('toast-root');
  const t = el('div', { class: `toast ${type}` }, msg);
  root.append(t);
  setTimeout(() => t.remove(), ms);
}

// v0.6.8：打开中的弹窗注册表——视图切换/会话失效时统一关闭；
// 挂在 #modal-root 的弹窗不随 view-root 清理，残留弹窗的回调会操作已销毁的视图
const openModals = new Set();
export function closeAllModals() {
  [...openModals].forEach(m => m.close());
}

// v0.6.11：登记外部手工构造的弹窗（不走 modal() 的，如 playback.js 的回放弹窗），
// 使视图切换/会话失效时 closeAllModals() 能统一关闭；返回注销函数，close 自身时调用
export function registerModal(m) {
  openModals.add(m);
  return () => openModals.delete(m);
}

export function modal({ title, body, footer, wide = false, onClose, persistent = false }) {
  // persistent（v0.6.8）：禁用遮罩点击/ESC/× 关闭——用于恢复码等"误关即数据丢失"的弹窗，
  // 只能通过 footer 的明确按钮关闭
  const overlay = el('div', { class: 'modal-overlay' });
  const box = el('div', { class: `modal${wide ? ' wide' : ''}` });
  const closeBtn = persistent ? null : el('span', { class: 'x', onclick: close }, '×');
  // v0.6.5：ESC 关闭——仅响应最顶层弹窗（多层叠加时 modal-root 的最后子节点）
  const onKey = persistent ? null : e => {
    if (e.key !== 'Escape') return;
    if (document.getElementById('modal-root').lastElementChild !== overlay) return;
    m.close();
  };
  const m = {
    box,
    close: () => {
      overlay.remove();
      openModals.delete(m);
      if (onKey) document.removeEventListener('keydown', onKey);
      onClose && onClose();
    },
  };
  function close(e) { if (e && e.target !== overlay && e.type !== 'click') return; m.close(); }
  box.append(
    el('div', { class: 'modal-head' }, title, closeBtn),
    el('div', { class: 'modal-body' }, body),
  );
  if (footer) box.append(el('div', { class: 'modal-foot' }, footer));
  overlay.append(box);
  overlay.addEventListener('mousedown', e => { if (!persistent && e.target === overlay) m.close(); });
  if (onKey) document.addEventListener('keydown', onKey);
  openModals.add(m);
  document.getElementById('modal-root').append(overlay);
  return m;
}

export function confirmDialog(title, message, danger = false) {
  // v0.6.11：按钮 handler 必须先 settle 再 close——close() 会同步触发 onClose，
  // 若先 close 则 onClose 的 resolve(false) 首次定局 Promise，「确定」永远返回 false，
  // 所有确认类操作（批量执行/删除/停用）静默失效（同 v0.6.5 askResume 的哨兵模式）
  return new Promise(resolve => {
    let settled = false;
    const settle = v => { if (!settled) { settled = true; resolve(v); } };
    const m = modal({
      title,
      body: el('p', { style: { margin: 0 } }, message),
      footer: [
        el('button', { class: 'btn', onclick: () => { settle(false); m.close(); } }, '取消'),
        el('button', {
          class: `btn ${danger ? 'btn-danger' : 'btn-primary'}`,
          onclick: () => { settle(true); m.close(); },
        }, '确定'),
      ],
      onClose: () => settle(false),
    });
  });
}

// v0.6.11：剥离 CSI/OSC 转义序列与 C0 控制字符——宿主可控文本（主机名/SSH 用户名等）
// 写入终端（term.writeln）前必须过滤，否则恶意转义序列可清屏/伪造提示符/发 OSC 52 剪贴板请求
export function stripAnsi(s) {
  return String(s ?? '')
    .replace(/\x1b\[[0-9;?]*[ -/]*[@-~]/g, '')   // CSI 序列
    .replace(/\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)?/g, '') // OSC 序列（BEL 或 ST 结尾）
    .replace(/[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]/g, '');  // 其余 C0 控制字符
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
  CANCELLED: ['gray', '已取消'], // v0.8（F12）：批量任务级与结果行级共用
};

export function statusBadge(status) {
  const [cls, label] = STATUS_BADGE[status] || ['gray', status];
  return el('span', { class: `badge ${cls}` }, label);
}
