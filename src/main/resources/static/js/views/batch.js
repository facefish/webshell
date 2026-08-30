// 批量执行视图（F6）：创建（占位符/主机勾选/二次确认）+ 任务详情轮询 + 历史/重跑
import { get, post } from '../api.js';
import { el, toast, modal, confirmDialog, fmtTime, fmtDuration, statusBadge } from '../ui.js';

let pollTimer = null;
let currentDetailTask = null;

export function render(root, api) {
  const layout = el('div', { class: 'batch-layout' });
  root.append(layout);

  let hosts = [];
  let commands = [];

  // ---------- 创建表单 ----------
  const cmdInput = el('textarea', {
    class: 'inp', rows: 4, style: { width: '100%' },
    placeholder: '要执行的命令，支持 {{变量}} 占位符，例如：\nsystemctl status {{service}} --no-pager',
  });
  const varBox = el('div', { style: { display: 'flex', flexWrap: 'wrap', gap: 10 } });
  const timeoutInput = el('input', { class: 'inp', type: 'number', value: 60, min: 1, max: 300, style: { width: 100 } });
  const hostGrid = el('div', { class: 'host-check-grid' });
  const selectedCount = el('span', { class: 'hint' }, '已选 0 台');

  function updateVars() {
    const names = [...new Set((cmdInput.value.match(/\{\{\s*([A-Za-z0-9_.\-\u4e00-\u9fa5]+)\s*\}\}/g) || [])
      .map(s => s.replace(/\{\{\s*|\s*\}\}/g, '')))];
    varBox.replaceChildren();
    if (!names.length) {
      varBox.append(el('span', { class: 'hint' }, '命令中无占位符'));
      return;
    }
    for (const name of names) {
      varBox.append(el('label', { style: { display: 'flex', gap: 6, alignItems: 'center' } },
        el('span', { class: 'mono hint' }, `{{${name}}}`),
        el('input', { class: 'inp var-input', 'data-var': name, placeholder: `填写 ${name}` })));
    }
  }
  cmdInput.addEventListener('input', updateVars);

  function selectedHostIds() {
    return [...hostGrid.querySelectorAll('input[type=checkbox]:checked')].map(c => parseInt(c.dataset.hostId));
  }
  function updateSelectedCount() {
    selectedCount.textContent = `已选 ${selectedHostIds().length} 台`;
  }

  function renderHostGrid() {
    hostGrid.replaceChildren();
    const groups = new Map();
    for (const h of hosts) {
      const g = h.groupName || '默认分组';
      if (!groups.has(g)) groups.set(g, []);
      groups.get(g).push(h);
    }
    for (const [g, list] of groups) {
      hostGrid.append(el('div', { class: 'hint', style: { width: '100%', padding: '2px 0' } },
        g,
        el('a', {
          style: { marginLeft: 10, cursor: 'pointer' },
          onclick: () => {
            const inGroup = [...hostGrid.querySelectorAll(`input[data-group="${CSS.escape(g)}"]`)];
            const allChecked = inGroup.every(c => c.checked);
            inGroup.forEach(c => { c.checked = !allChecked; c.closest('.host-check').classList.toggle('checked', c.checked); });
            updateSelectedCount();
          },
        }, '全选/反选')));
      for (const h of list) {
        const cb = el('input', { type: 'checkbox', 'data-host-id': h.id, 'data-group': g });
        cb.addEventListener('change', () => {
          cb.closest('.host-check').classList.toggle('checked', cb.checked);
          updateSelectedCount();
        });
        hostGrid.append(el('label', { class: 'host-check' }, cb,
          el('b', {}, h.name), el('span', { class: 'hint mono' }, h.hostname)));
      }
    }
    if (!hosts.length) hostGrid.append(el('span', { class: 'hint' }, '暂无主机，请先到「主机」页添加'));
    updateSelectedCount();
  }

  const createPanel = el('div', { class: 'panel' },
    el('div', { class: 'panel-head' },
      el('h2', {}, '新建批量任务'),
      el('span', { class: 'hint' }, 'exec 非交互执行：vim/sudo 密码等交互命令会超时失败（F6.7）'),
      el('div', { class: 'spacer' }),
      el('label', { style: { display: 'flex', gap: 6, alignItems: 'center' } }, '超时(秒)', timeoutInput),
    ),
    el('div', { class: 'panel-body' },
      el('label', { class: 'fld' }, '命令内容', cmdInput),
      varBox,
      el('div', { class: 'hint', style: { marginBottom: 6 } }, '选择主机：'),
      hostGrid,
      el('div', { style: { display: 'flex', alignItems: 'center', gap: 12, marginTop: 14 } },
        selectedCount,
        el('div', { class: 'spacer' }),
        (() => {
          const select = el('select', { class: 'inp' }, el('option', { value: '' }, '从命令库选择…'));
          get('/api/commands').then(list => {
            commands = list;
            for (const c of list) select.append(el('option', { value: c.id }, c.name));
          }).catch(() => {});
          select.addEventListener('change', () => {
            const c = commands.find(x => x.id === parseInt(select.value));
            if (c) { cmdInput.value = c.content; updateVars(); }
            select.value = '';
          });
          return select;
        })(),
        el('button', {
          class: 'btn btn-primary',
          onclick: submitTask,
        }, '执行'),
      ),
    ),
  );

  async function submitTask() {
    const commandText = cmdInput.value.trim();
    if (!commandText) return toast('请输入命令', 'warn');
    const hostIds = selectedHostIds();
    if (!hostIds.length) return toast('请选择主机', 'warn');
    const variables = {};
    for (const inp of varBox.querySelectorAll('.var-input')) {
      if (!inp.value.trim()) return toast(`请填写 {{${inp.dataset.var}}}`, 'warn');
      variables[inp.dataset.var] = inp.value.trim();
    }
    // 执行前二次确认（F6.8/S12）
    const ok = await confirmDialog('确认执行',
      `将对 ${hostIds.length} 台主机执行：\n\n${commandText}\n\n超时 ${timeoutInput.value}s，确认继续？`);
    if (!ok) return;
    try {
      const res = await post('/api/batch-tasks', {
        commandText, variables, hostIds,
        timeoutSec: parseInt(timeoutInput.value) || 60,
      });
      if (res.status === 'REJECTED') {
        toast('任务被拒绝：包含未授权主机', 'err');
      } else {
        toast(`任务 #${res.taskId} 已创建`, 'ok');
      }
      showDetail(res.taskId);
      loadHistory();
    } catch (e) { toast(e.message, 'err'); }
  }

  // ---------- 历史列表 ----------
  const histWrap = el('div', { class: 'panel' },
    el('div', { class: 'panel-head' },
      el('h2', {}, '任务历史'),
      el('button', { class: 'btn btn-sm', onclick: loadHistory }, '刷新'),
    ),
    el('div', { class: 'tbl-wrap', id: 'hist-table' }),
  );

  async function loadHistory() {
    const box = document.getElementById('hist-table');
    if (!box) return;
    try {
      const data = await get('/api/batch-tasks?size=15');
      box.replaceChildren(el('table', { class: 'tbl' },
        el('thead', {}, el('tr', {}, ['#', '命令', '状态', '成功/失败/超时', '发起人', '开始时间', '耗时', '操作'].map(t => el('th', {}, t)))),
        el('tbody', {},
          data.items.map(t => el('tr', {},
            el('td', {}, `#${t.id}`),
            el('td', { class: 'mono', style: { maxWidth: 320, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' } }, t.commandText),
            el('td', {}, statusBadge(t.status)),
            el('td', {}, `${t.success} / ${t.failed} / ${t.timeout}`),
            el('td', {}, t.username),
            el('td', { class: 'hint' }, fmtTime(t.createdAt)),
            el('td', { class: 'hint' }, t.finishedAt ? fmtDuration(new Date(t.finishedAt) - new Date(t.createdAt)) : '-'),
            el('td', {},
              el('button', { class: 'btn btn-sm', onclick: () => showDetail(t.id) }, '详情'),
              el('button', {
                class: 'btn btn-sm', style: { marginLeft: 6 },
                onclick: async () => {
                  if (await confirmDialog('重新执行', `以相同参数重跑任务 #${t.id}？`)) {
                    try {
                      const res = await post(`/api/batch-tasks/${t.id}/rerun`);
                      toast(`新任务 #${res.taskId}`, 'ok');
                      showDetail(res.taskId);
                      loadHistory();
                    } catch (e) { toast(e.message, 'err'); }
                  }
                },
              }, '重跑'),
            ),
          ))),
      ));
    } catch (e) { toast(e.message, 'err'); }
  }

  // ---------- 任务详情（2s 轮询，F6.5） ----------
  const detailPanel = el('div', { class: 'panel', style: { display: 'none' } },
    el('div', { class: 'panel-head' },
      el('h2', { id: 'detail-title' }, '任务详情'),
      el('span', { id: 'detail-status' }),
      el('div', { class: 'spacer' }),
      el('button', { class: 'btn btn-sm', onclick: () => { detailPanel.style.display = 'none'; } }, '收起'),
    ),
    el('div', { class: 'panel-body', id: 'detail-body' }),
  );

  function showDetail(taskId) {
    detailPanel.style.display = '';
    currentDetailTask = taskId;
    pollDetail();
  }

  async function pollDetail() {
    const body = document.getElementById('detail-body');
    if (!body || currentDetailTask === null) return;
    let task;
    try {
      task = await get(`/api/batch-tasks/${currentDetailTask}`);
    } catch (e) {
      body.replaceChildren(el('div', { class: 'hint' }, e.message));
      return;
    }
    document.getElementById('detail-title').textContent = `任务 #${task.id} 详情`;
    document.getElementById('detail-status').replaceChildren(statusBadge(task.status));

    const running = task.status === 'RUNNING';
    body.replaceChildren(
      el('div', { class: 'chips', style: { marginBottom: 12 } },
        el('span', { class: 'badge gray' }, `共 ${task.total} 台`),
        el('span', { class: 'badge green' }, `成功 ${task.success}`),
        el('span', { class: 'badge red' }, `失败 ${task.failed}`),
        el('span', { class: 'badge yellow' }, `超时 ${task.timeout}`),
        el('span', { class: 'badge blue' }, `超时上限 ${task.timeoutSec}s`),
        el('span', { class: 'badge gray' }, `${task.username} · ${fmtTime(task.createdAt)}`),
      ),
      el('pre', { class: 'out', style: { marginBottom: 12 } }, `# ${task.commandText}`),
      el('div', { style: { display: 'flex', flexDirection: 'column', gap: 8 } },
        task.results.map(r => el('div', { class: 'result-card' },
          el('div', { class: 'rc-head', onclick: e => e.currentTarget.parentElement.classList.toggle('open') },
            el('b', {}, r.hostName),
            el('span', { class: 'hint mono' }, r.hostEndpoint),
            statusBadge(r.status),
            r.exitCode !== null && r.exitCode !== undefined ? el('span', { class: `badge ${r.exitCode === 0 ? 'green' : 'red'}` }, `exit ${r.exitCode}`) : null,
            r.durationMs ? el('span', { class: 'hint' }, fmtDuration(r.durationMs)) : null,
            r.errorMsg ? el('span', { class: 'hint', style: { color: '#f85149' } }, r.errorMsg) : null,
          ),
          el('div', { class: 'rc-body' },
            r.stdout ? el('div', { class: 'hint' }, 'stdout') : null,
            r.stdout ? el('pre', { class: 'out' }, r.stdout) : null,
            r.stderr ? el('div', { class: 'hint', style: { marginTop: 8 } }, 'stderr') : null,
            r.stderr ? el('pre', { class: 'out', style: { color: '#ffadaa' } }, r.stderr) : null,
            (!r.stdout && !r.stderr && !r.errorMsg) ? el('span', { class: 'hint' }, '（无输出）') : null,
          ),
        ))),
    );
    if (running && currentDetailTask === task.id) {
      if (pollTimer) clearTimeout(pollTimer);
      pollTimer = setTimeout(pollDetail, 2000);
    } else {
      loadHistory();
    }
  }

  layout.append(createPanel, detailPanel, histWrap);

  get('/api/hosts').then(list => { hosts = list; renderHostGrid(); }).catch(e => toast(e.message, 'err'));
  updateVars();
  loadHistory();
  return {};
}

export function destroy() {
  if (pollTimer) clearTimeout(pollTimer);
  currentDetailTask = null;
}
