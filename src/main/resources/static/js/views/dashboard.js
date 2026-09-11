// 概览仪表盘（v0.6）：主机健康/会话/批量执行只读聚合，60s 自动刷新。
// 权限范围由后端控制（非 ADMIN 仅见本人与可见主机数据），前端只负责展示。
import { get } from '../api.js';
import { el, toast, fmtTime, statusBadge } from '../ui.js';

let timer = null;

export function render(root) {
  const refreshBtn = el('button', { class: 'btn btn-sm', onclick: () => load() }, '刷新');
  const cards = el('div', { class: 'dash-cards' });
  const chartBody = el('div', { class: 'dash-bars' });
  const groupsBody = el('div', { class: 'tbl-wrap' });
  const sessionsBody = el('div', { class: 'tbl-wrap' });
  const tasksBody = el('div', { class: 'tbl-wrap' });

  root.append(el('div', { class: 'page dash-page' },
    el('div', { class: 'toolbar' },
      el('h2', { style: { margin: 0, fontSize: 17 } }, '概览'),
      el('span', { class: 'hint', style: { marginLeft: 10 } }, '主机巡检 / 终端会话 / 批量执行一览，每 60 秒自动刷新'),
      el('span', { class: 'spacer' }), refreshBtn),
    cards,
    el('div', { class: 'panel' },
      el('div', { class: 'panel-head' },
        el('h2', {}, '近 7 天活动'),
        el('span', { class: 'dash-legend' },
          el('i', { class: 'dot s' }), '终端会话', el('i', { class: 'dot t' }), '批量任务')),
      chartBody),
    el('div', { class: 'dash-grid' },
      el('div', { class: 'panel' },
        el('div', { class: 'panel-head' }, el('h2', {}, '主机分组健康')), groupsBody),
      el('div', { class: 'panel' },
        el('div', { class: 'panel-head' }, el('h2', {}, '最近终端会话')), sessionsBody)),
    el('div', { class: 'panel' },
      el('div', { class: 'panel-head' }, el('h2', {}, '最近批量任务')), tasksBody),
  ));

  async function load() {
    let d;
    try {
      d = await get('/api/stats');
    } catch (e) { toast(e.message, 'err'); return; }
    if (!document.body.contains(cards)) return; // 视图已销毁，丢弃迟到响应
    renderCards(d);
    renderChart(d.trend);
    renderGroups(d.hosts.groups);
    renderSessions(d.recent.sessions);
    renderTasks(d.recent.tasks);
  }

  function renderCards(d) {
    cards.replaceChildren(
      card('主机', d.hosts.total, `UP ${d.hosts.up} · DOWN ${d.hosts.down} · 未检 ${d.hosts.unchecked}`,
        d.hosts.down > 0 ? 'bad' : ''),
      card('活动会话', d.sessions.active, `暂留中 ${d.sessions.parked} · 24h 结束 ${d.sessions.closed24h}`),
      card('近 7 天批量成功率',
        d.batch.successRate7d == null ? '-' : `${d.batch.successRate7d}%`,
        `运行中 ${d.batch.running} · 24h ${d.batch.last24h} · 7 天 ${d.batch.last7d}`,
        d.batch.successRate7d != null && d.batch.successRate7d < 100 && d.batch.last7d > 0 ? 'warn' : ''),
      card('命令库', d.commands.mine + d.commands.shared, `我的 ${d.commands.mine} · 共享 ${d.commands.shared}`),
    );
  }

  function card(title, num, sub, numCls = '') {
    return el('div', { class: 'dash-card' },
      el('div', { class: 'dash-card-title' }, title),
      el('div', { class: `dash-num ${numCls}` }, String(num)),
      el('div', { class: 'hint' }, sub));
  }

  // 纯 CSS 双系列柱状图（无图表库，遵守 no-build 约束）；0 值高度为 0 自然隐藏
  function renderChart(trend) {
    const max = Math.max(1, ...trend.map(t => Math.max(t.sessions, t.tasks)));
    chartBody.replaceChildren(...trend.map(t => el('div', {
      class: 'dash-bar-col',
      title: `${t.date} · 会话 ${t.sessions} · 批量 ${t.tasks}`,
    },
      el('div', { class: 'dash-bar-pair' },
        el('div', { class: 'dash-bar s', style: { height: `${Math.round(t.sessions / max * 100)}%` } }),
        el('div', { class: 'dash-bar t', style: { height: `${Math.round(t.tasks / max * 100)}%` } })),
      el('div', { class: 'dash-bar-label' }, t.date.slice(5)),
    )));
  }

  function renderGroups(groups) {
    if (!groups.length) {
      groupsBody.replaceChildren(el('div', { class: 'panel-body hint' }, '暂无可见主机'));
      return;
    }
    groupsBody.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {}, ['分组', '总数', 'UP', 'DOWN'].map(t => el('th', {}, t)))),
      el('tbody', {}, groups.map(g => el('tr', {},
        el('td', {}, g.name),
        el('td', {}, String(g.total)),
        el('td', { style: { color: 'var(--green)' } }, String(g.up)),
        el('td', { style: { color: g.down > 0 ? 'var(--red)' : 'inherit' } }, String(g.down)))))));
  }

  function renderSessions(list) {
    sessionsBody.replaceChildren(emptyOrTable(list, ['用户', '主机', '状态', '开始', '结束'], list.map(s => el('tr', {},
      el('td', {}, s.username),
      el('td', {}, s.hostName),
      el('td', {}, stateBadge(s)),
      el('td', { class: 'hint' }, fmtTime(s.startedAt)),
      el('td', { class: 'hint' }, s.endedAt ? fmtTime(s.endedAt) : '-')))));
  }

  function renderTasks(list) {
    tasksBody.replaceChildren(emptyOrTable(list, ['命令', '状态', '成功/总数', '发起人', '时间'], list.map(t => el('tr', {},
      el('td', { class: 'mono', style: { maxWidth: 480, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }, title: t.command }, t.command),
      el('td', {}, statusBadge(t.status)),
      el('td', {}, `${t.successCount}/${t.totalHosts}`),
      el('td', {}, t.username),
      el('td', { class: 'hint' }, fmtTime(t.createdAt))))));
  }

  function emptyOrTable(list, headers, rows) {
    if (!list.length) return el('div', { class: 'panel-body hint' }, '暂无数据');
    return el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {}, headers.map(t => el('th', {}, t)))),
      el('tbody', {}, rows));
  }

  function stateBadge(s) {
    if (s.state === 'ACTIVE') return el('span', { class: 'badge blue' }, '进行中');
    if (s.state === 'PARKED') return el('span', { class: 'badge yellow' }, '暂留中');
    return el('span', { class: 'badge gray' }, '已结束');
  }

  load();
  timer = setInterval(load, 60000);
  return {};
}

export function destroy() {
  if (timer) clearInterval(timer);
  timer = null;
}
