// 审计视图（F4）：终端会话列表 + asciinema 回放 + 操作日志
import { get } from '../api.js';
import { el, toast, modal, fmtTime } from '../ui.js';
import { openPlayback } from '../playback.js';

export function render(root) {
  let subTab = 'sessions';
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
    el('a', { onclick: () => { subTab = t.key; renderTabs(); load(); } }, t.label)));

  function renderTabs() {
    [...tabsBar.children].forEach((a, i) =>
      a.classList.toggle('active', TABS[i].key === subTab));
  }

  // 过滤器
  const userFilter = el('input', { class: 'inp', placeholder: '按用户过滤…', style: { width: 140 } });
  const hostFilter = el('input', { class: 'inp', placeholder: '按主机过滤…', style: { width: 140 } });
  const refreshBtn = el('button', { class: 'btn btn-sm', onclick: () => load() }, '刷新');
  // F12.1：审计导出（仅 ADMIN，后端校验）
  const exportBtn = el('button', {
    class: 'btn btn-sm',
    onclick: () => {
      const type = subTab === 'logs' ? 'logs' : 'sessions';
      const params = new URLSearchParams({ type });
      if (type === 'sessions') {
        if (userFilter.value.trim()) params.set('user', userFilter.value.trim());
        if (hostFilter.value.trim()) params.set('host', hostFilter.value.trim());
      }
      window.open(`/api/audit/export?${params}`);
    },
  }, '导出 CSV');
  let page_ = 0;

  function renderFilters() {
    const box = document.getElementById('audit-filters');
    box.replaceChildren();
    if (subTab === 'sessions') {
      box.append(userFilter, hostFilter, refreshBtn, exportBtn);
      userFilter.oninput = () => { page_ = 0; load(); };
      hostFilter.oninput = () => { page_ = 0; load(); };
    } else {
      box.append(refreshBtn, exportBtn);
    }
  }

  async function load() {
    const box = document.getElementById('audit-table');
    if (!box) return;
    try {
      if (subTab === 'sessions') {
        const params = new URLSearchParams({ page: page_, size: 30 });
        if (userFilter.value.trim()) params.set('user', userFilter.value.trim());
        if (hostFilter.value.trim()) params.set('host', hostFilter.value.trim());
        const data = await get(`/api/sessions?${params}`);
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
        ), el('div', { class: 'pagination' },
          el('button', { class: 'btn btn-sm', disabled: page_ <= 0 ? '' : null, onclick: () => { page_--; load(); } }, '上一页'),
          el('span', {}, ` ${page_ + 1} / ${Math.max(data.totalPages, 1)} `),
          el('button', { class: 'btn btn-sm', disabled: page_ >= data.totalPages - 1 ? '' : null, onclick: () => { page_++; load(); } }, '下一页'),
        ));
      } else {
        const data = await get('/api/audit-logs?page=0&size=50');
        box.replaceChildren(el('table', { class: 'tbl' },
          el('thead', {}, el('tr', {}, ['时间', '用户', '事件', '详情'].map(t => el('th', {}, t)))),
          el('tbody', {},
            data.items.map(l => el('tr', {},
              el('td', { class: 'hint' }, fmtTime(l.createdAt)),
              el('td', {}, l.username),
              el('td', {}, el('span', { class: 'badge gray' }, l.action)),
              el('td', { class: 'mono', style: { fontSize: 12, maxWidth: 600, whiteSpace: 'pre-wrap' } }, l.detail),
            ))),
        ));
      }
    } catch (e) { toast(e.message, 'err'); }
  }

  renderTabs();
  renderFilters();
  load();
  return {};
}

export function destroy() { /* 无定时器 */ }
