// 审计视图（F4）：终端会话列表 + asciinema 回放 + 操作日志
// v0.3.2：操作日志补过滤（用户/时间）与分页（此前写死 page=0&size=50，第 51 条起不可见）；
// 会话列表补时间范围与状态过滤；两种导出携带当前过滤条件（后端 SQL 下推）。
// v0.5.1：非 ADMIN 仅见本人数据（后端属主过滤），隐藏「按用户过滤」与「导出 CSV」
//（导出本就仅 ADMIN，原先按钮对普通用户点击必 403）。
import { get } from '../api.js';
import { el, toast, fmtTime } from '../ui.js';
import { openPlayback } from '../playback.js';
// v0.6.11：过滤防抖定时器提到模块级——render 内闭包变量 destroy 够不到，
// 销毁后 300ms 内迟到的 load() 会写入重新渲染的同 id 表格（审计数据正确性）
let filterTimer = null;
export function render(root, api) {
  const isAdmin = api.me.role === 'ADMIN';
  let subTab = 'sessions';
  let page_ = 0;
  const tabsBar = el('div', { class: 'audit-tabs' });
  const content = el('div', { class: 'panel', style: { margin: 0, height: 'calc(100% - 44px)', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head', id: 'audit-filters' }),
    el('div', { class: 'tbl-wrap', id: 'audit-table', style: { flex: 1 } }),
  );
  const page = el('div', { class: 'page', style: { display: 'flex', flexDirection: 'column' } },
    tabsBar, content);
  root.append(page);

  const TABS = [
    { key: 'sessions', label: '终端会话' },
    { key: 'logs', label: '操作日志' },
  ];
  tabsBar.replaceChildren(...TABS.map(t =>
    el('a', { onclick: () => { subTab = t.key; page_ = 0; renderTabs(); renderFilters(); load(); } }, t.label)));

  function renderTabs() {
    [...tabsBar.children].forEach((a, i) =>
      a.classList.toggle('active', TABS[i].key === subTab));
  }

  // ---------- 过滤器（两个页签共享用户/时间，会话页签独有主机/状态） ----------
  const userFilter = el('input', { class: 'inp', placeholder: '按用户过滤…', style: { width: 130 } });
  const hostFilter = el('input', { class: 'inp', placeholder: '按主机过滤…', style: { width: 130 } });
  const fromFilter = el('input', { class: 'inp', type: 'datetime-local', step: 1, title: '开始时间', style: { width: 205 } });
  const toFilter = el('input', { class: 'inp', type: 'datetime-local', step: 1, title: '结束时间', style: { width: 205 } });
  const stateFilter = el('select', { class: 'inp', style: { width: 100 } },
    el('option', { value: '' }, '全部状态'),
    el('option', { value: 'ACTIVE' }, '进行中'),
    el('option', { value: 'PARKED' }, '暂留中'),
    el('option', { value: 'CLOSED' }, '已结束'));
  const refreshBtn = el('button', { class: 'btn btn-sm', onclick: () => load() }, '刷新');
  // F12.1：审计导出（仅 ADMIN，后端校验），携带当前过滤条件
  const exportBtn = el('button', { class: 'btn btn-sm', onclick: doExport }, '导出 CSV');
  // 文本输入 300ms 防抖；下拉/时间选择只听 change——oninput+onchange 双绑会让
  // select 一次变更触发两次请求
  function bindFilter(node, debounce) {
    if (debounce) {
      node.addEventListener('input', () => {
        clearTimeout(filterTimer);
        filterTimer = setTimeout(() => { page_ = 0; load(); }, 300);
      });
    } else {
      node.addEventListener('change', () => { page_ = 0; load(); });
    }
  }

  function renderFilters() {
    const box = document.getElementById('audit-filters');
    box.replaceChildren();
    // v0.5.1：非 ADMIN 仅见本人数据，「按用户过滤」与「导出」仅对 ADMIN 有意义
    if (subTab === 'sessions') {
      box.append(...(isAdmin ? [userFilter] : []), hostFilter, stateFilter, fromFilter, toFilter, refreshBtn,
        ...(isAdmin ? [exportBtn] : []));
    } else {
      box.append(...(isAdmin ? [userFilter] : []), fromFilter, toFilter, refreshBtn,
        ...(isAdmin ? [exportBtn] : []));
    }
  }

  // v0.6.4：datetime-local 的值是浏览器本地墙钟时间，必须先转成 ISO Instant 再提交——
  // 原样提交时后端 parseInstant 按"服务器时区"解释，跨时区部署下 from/to 边界整体偏移
  function toIso(localValue) {
    if (!localValue) return null;
    const d = new Date(localValue); // 按浏览器本地时区解析
    return isNaN(d) ? null : d.toISOString(); // UTC + Z 后缀，后端 Instant.parse 直接命中
  }

  function filterParams() {
    const p = {};
    if (userFilter.value.trim()) p.user = userFilter.value.trim();
    const from = toIso(fromFilter.value), to = toIso(toFilter.value);
    if (from) p.from = from;
    if (to) p.to = to;
    if (subTab === 'sessions') {
      if (hostFilter.value.trim()) p.host = hostFilter.value.trim();
      if (stateFilter.value) p.state = stateFilter.value;
    }
    return p;
  }

  function doExport() {
    const params = new URLSearchParams({ type: subTab === 'logs' ? 'logs' : 'sessions', ...filterParams() });
    // v0.6.5：fetch+blob（原 window.open 在 401/403 时新标签页直接显示裸 JSON，
    // 且不触发全局登出流程；files.js/hosts.js 同类下载均已为此模式）
    (async () => {
      try {
        const res = await fetch(`/api/audit/export?${params}`);
        if (!res.ok) {
          if (res.status === 401) window.dispatchEvent(new CustomEvent('app:unauthorized'));
          let data = {}; try { data = await res.json(); } catch { /* 空响应 */ }
          throw new Error((data && data.message) || `HTTP ${res.status}`);
        }
        const blob = await res.blob();
        const name = `audit-${subTab}-${new Date().toISOString().slice(0, 10)}.csv`;
        const a = el('a', { href: URL.createObjectURL(blob), download: name });
        document.body.append(a); a.click(); a.remove(); URL.revokeObjectURL(a.href);
        toast('导出已开始', 'ok');
      } catch (e) { toast(`导出失败：${e.message}`, 'err', 6000); }
    })();
  }

  // ---------- 数据加载 ----------
  // v0.6.5：请求时序守卫——快速翻页/切换过滤时旧响应可能后到并覆盖新响应，
  // 渲染出的行与页码/过滤条件不符（合规场景数据正确性问题），过期响应直接丢弃
  let loadSeq = 0;
  async function load() {
    const box = document.getElementById('audit-table');
    if (!box) return;
    const seq = ++loadSeq;
    try {
      const params = new URLSearchParams({ page: page_, size: subTab === 'sessions' ? 30 : 50, ...filterParams() });
      if (subTab === 'sessions') {
        const data = await get(`/api/sessions?${params}`);
        if (seq !== loadSeq) return;
        box.replaceChildren(el('table', { class: 'tbl' },
          el('thead', {}, el('tr', {}, ['#', '用户', '主机', '来源 IP', '开始', '结束', '结束原因', '回放'].map(t => el('th', {}, t)))),
          el('tbody', {},
            data.items.map(s => el('tr', {},
              el('td', {}, `#${s.id}`),
              el('td', {}, s.username),
              el('td', {}, s.hostName),
              el('td', { class: 'mono hint' }, s.clientIp),
              el('td', { class: 'hint' }, fmtTime(s.startedAt)),
              el('td', { class: 'hint' }, s.endedAt ? fmtTime(s.endedAt)
                : (s.state === 'PARKED'
                  ? el('span', { class: 'badge yellow' }, '暂留中')
                  : el('span', { class: 'badge blue' }, '进行中'))),
              el('td', {}, s.endReason ? el('span', { class: 'badge gray' }, s.endReason) : '-'),
              el('td', {}, s.recording
                ? el('button', { class: 'btn btn-sm', onclick: () => openPlayback(s.id, `会话 #${s.id} · ${s.username} · ${s.hostName}`) }, '▶ 回放')
                : el('span', { class: 'hint' }, '无录制')),
            ))),
        ), paginationRow(data));
      } else {
        const data = await get(`/api/audit-logs?${params}`);
        if (seq !== loadSeq) return;
        box.replaceChildren(el('table', { class: 'tbl' },
          el('thead', {}, el('tr', {}, ['时间', '用户', '事件', '详情'].map(t => el('th', {}, t)))),
          el('tbody', {},
            data.items.map(l => el('tr', {},
              el('td', { class: 'hint' }, fmtTime(l.createdAt)),
              el('td', {}, l.username),
              el('td', {}, el('span', { class: 'badge gray' }, l.action)),
              el('td', { class: 'mono', style: { fontSize: 12, maxWidth: 600, whiteSpace: 'pre-wrap' } }, l.detail),
            ))),
        ), paginationRow(data));
      }
    } catch (e) { toast(e.message, 'err'); }
  }

  function paginationRow(data) {
    return el('div', { class: 'pagination' },
      el('button', { class: 'btn btn-sm', disabled: page_ <= 0 ? '' : null, onclick: () => { page_--; load(); } }, '上一页'),
      el('span', {}, ` 共 ${data.totalElements} 条 · ${page_ + 1} / ${Math.max(data.totalPages, 1)} `),
      el('button', { class: 'btn btn-sm', disabled: page_ >= data.totalPages - 1 ? '' : null, onclick: () => { page_++; load(); } }, '下一页'),
    );
  }

  renderTabs();
  renderFilters();
  bindFilter(userFilter, true);
  bindFilter(hostFilter, true);
  bindFilter(stateFilter, false);
  bindFilter(fromFilter, false);
  bindFilter(toFilter, false);
  load();
  return {};
}

export function destroy() { // v0.6.11：清掉挂起的过滤防抖，防止销毁后迟到 load() 污染重渲染的表格
  clearTimeout(filterTimer);
  filterTimer = null;
}
