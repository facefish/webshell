// 批量执行视图（F6）：创建（占位符/主机勾选/二次确认）+ 任务详情轮询 + 历史/重跑
// v0.3.3：详情轮询只携带输出预览，完整输出按需拉取（结果级缓存）；轮询重渲染保持展开状态
import { get, post } from '../api.js';
import { el, toast, modal, confirmDialog, fmtTime, fmtDuration, statusBadge } from '../ui.js';

let pollTimer = null;
let currentDetailTask = null;
let pollFails = 0; // v0.6.4：详情轮询连续失败计数（单次瞬时错误不再永久停摆）

export function render(root, api) {
  const layout = el('div', { class: 'batch-layout' });
  root.append(layout);

  let hosts = [];
  let commands = [];
  // v0.6.4：勾选状态唯一源——此前勾选只活在 checkbox DOM 上，搜索重绘即全部丢失
  const selectedIds = new Set();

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
    return [...selectedIds];
  }
  function updateSelectedCount() {
    selectedCount.textContent = `已选 ${selectedIds.size} 台`;
  }

  // v0.6.3：主机勾选网格搜索框（与终端侧栏/主机页对齐）
  let hostSearch = '';
  const hostSearchInput = el('input', {
    class: 'inp', placeholder: '搜索主机…', style: { width: 160, marginBottom: 6 },
    oninput: e => { hostSearch = e.target.value.trim().toLowerCase(); renderHostGrid(); },
  });

  // v0.6.4：搜索只影响显示，勾选状态由 selectedIds 承载、重绘时回填
  function renderHostGrid() {
    hostGrid.replaceChildren();
    const groups = new Map();
    for (const h of hosts) {
      if (hostSearch && !`${h.name} ${h.hostname}`.toLowerCase().includes(hostSearch)) continue;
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
            // 对该组"当前可见"的主机整体翻转（语义=选你看到的，不暗中选中被过滤掉的主机）
            const allChecked = list.every(h => selectedIds.has(h.id));
            list.forEach(h => allChecked ? selectedIds.delete(h.id) : selectedIds.add(h.id));
            renderHostGrid();
          },
        }, '全选/反选')));
      for (const h of list) {
        const cb = el('input', {
          type: 'checkbox', 'data-host-id': h.id, 'data-group': g,
          checked: selectedIds.has(h.id) ? '' : null,
        });
        cb.addEventListener('change', () => {
          cb.checked ? selectedIds.add(h.id) : selectedIds.delete(h.id);
          cb.closest('.host-check').classList.toggle('checked', cb.checked);
          updateSelectedCount();
        });
        hostGrid.append(el('label', { class: 'host-check' + (selectedIds.has(h.id) ? ' checked' : '') }, cb,
          el('b', {}, h.name), el('span', { class: 'hint mono' }, h.hostname)));
      }
    }
    if (!hosts.length) hostGrid.append(el('span', { class: 'hint' }, '暂无主机，请先到「主机」页添加'));
    updateSelectedCount();
  }

  // v0.6.1：执行按钮（submitTask 期间禁用，防双击叠出两个确认框/重复创建多主机任务）
  const execBtn = el('button', {
    class: 'btn btn-primary',
    onclick: () => submitTask(),
  }, '执行');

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
      el('div', { style: { display: 'flex', alignItems: 'center', gap: 10, marginBottom: 6 } },
        el('span', { class: 'hint' }, '选择主机：'),
        hostSearchInput),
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
        execBtn,
      ),
    ),
  );

  async function submitTask() {
    if (execBtn.disabled) return;
    const commandText = cmdInput.value.trim();
    if (!commandText) return toast('请输入命令', 'warn');
    const hostIds = selectedHostIds();
    if (!hostIds.length) return toast('请选择主机', 'warn');
    const variables = {};
    for (const inp of varBox.querySelectorAll('.var-input')) {
      if (!inp.value.trim()) return toast(`请填写 {{${inp.dataset.var}}}`, 'warn');
      variables[inp.dataset.var] = inp.value.trim();
    }
    // v0.6.4：超时值前端先 clamp 到 [1,300]（与后端 max-timeout-sec 对齐），
    // 手输超限值不再"看似生效"地原样提交后被服务端静默截断
    const timeoutSec = Math.min(Math.max(parseInt(timeoutInput.value) || 60, 1), 300);
    // 执行前二次确认（F6.8/S12）
    execBtn.disabled = true;
    try {
      const ok = await confirmDialog('确认执行',
        `将对 ${hostIds.length} 台主机执行：\n\n${commandText}\n\n超时 ${timeoutSec}s，确认继续？`);
      if (!ok) return;
      try {
        const res = await post('/api/batch-tasks', {
          commandText, variables, hostIds,
          timeoutSec,
        });
        if (res.status === 'REJECTED') {
          toast('任务被拒绝：包含未授权主机', 'err');
        } else {
          toast(`任务 #${res.taskId} 已创建`, 'ok');
        }
        showDetail(res.taskId);
        histPage = 0;
        loadHistory();
      } catch (e) { toast(e.message, 'err'); }
    } finally {
      execBtn.disabled = false;
    }
  }

  // ---------- 历史列表（v0.6.3：状态过滤 + 分页，此前写死 size=15 无翻页，第 16 条起不可达） ----------
  let histPage = 0;
  let histStatus = '';
  const statusSelect = el('select', {
    class: 'inp', style: { width: 120 },
    onchange: e => { histStatus = e.target.value; histPage = 0; loadHistory(); },
  },
    el('option', { value: '' }, '全部状态'),
    el('option', { value: 'RUNNING' }, '执行中'),
    el('option', { value: 'FINISHED' }, '全部成功'),
    el('option', { value: 'PARTIAL' }, '部分失败'),
    el('option', { value: 'REJECTED' }, '已拒绝'),
    el('option', { value: 'CANCELLED' }, '已取消'));

  const histWrap = el('div', { class: 'panel' },
    el('div', { class: 'panel-head' },
      el('h2', {}, '任务历史'),
      statusSelect,
      el('button', { class: 'btn btn-sm', onclick: loadHistory }, '刷新'),
    ),
    el('div', { class: 'tbl-wrap', id: 'hist-table' }),
  );

  function paginationRow(data) {
    return el('div', { class: 'pagination' },
      el('button', { class: 'btn btn-sm', disabled: histPage <= 0 ? '' : null, onclick: () => { histPage--; loadHistory(); } }, '上一页'),
      el('span', {}, ` ${histPage + 1} / ${Math.max(data.totalPages, 1)} `),
      el('button', { class: 'btn btn-sm', disabled: histPage >= data.totalPages - 1 ? '' : null, onclick: () => { histPage++; loadHistory(); } }, '下一页'),
    );
  }

  // v0.6.5：请求时序守卫——快速翻页/切状态过滤时旧响应可能后到覆盖新响应，
  // 显示的行与页码/过滤条件不符（pollDetail 已有同型守卫），过期响应直接丢弃
  let histSeq = 0;
  async function loadHistory() {
    const box = document.getElementById('hist-table');
    if (!box) return;
    const seq = ++histSeq;
    try {
      const params = new URLSearchParams({ page: histPage, size: 15 });
      if (histStatus) params.set('status', histStatus);
      const data = await get(`/api/batch-tasks?${params}`);
      if (seq !== histSeq) return;
      // v0.6.4：先判断再渲染——原先空页回退写在 replaceChildren 之后，空表先闪一下再重载
      if (!data.items.length && histPage > 0) { histPage = 0; loadHistory(); return; }
      box.replaceChildren(el('table', { class: 'tbl' },
        el('thead', {}, el('tr', {}, ['#', '命令', '状态', '成功/失败/超时', '发起人', '开始时间', '耗时', '操作'].map(t => el('th', {}, t)))),
        el('tbody', {},
          data.items.map(t => el('tr', {},
            el('td', {}, `#${t.id}`),
            el('td', { class: 'mono', style: { maxWidth: 320, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' } }, t.commandText),
            el('td', {}, statusBadge(t.status)),
            el('td', {}, `${t.success} / ${t.failed} / ${t.timeout}` + (t.cancelled ? ` / 取消${t.cancelled}` : '')),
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
      ), paginationRow(data));
      if (!data.items.length) box.append(el('div', { class: 'hint', style: { padding: 16 } },
        histStatus ? '该状态下暂无任务' : '暂无批量任务'));
    } catch (e) { toast(e.message, 'err'); }
  }

  // ---------- 任务详情（2s 轮询，F6.5） ----------
  // v0.8（F12）：取消按钮——仅 RUNNING 显示；已请求未收尾时禁用转「取消中…」
  const cancelBtn = el('button', {
    class: 'btn btn-sm', style: { display: 'none' },
    onclick: async () => {
      if (cancelBtn.disabled) return;
      const ok = await confirmDialog('取消任务',
        `确认取消任务 #${currentDetailTask}？\n\n正在执行的命令将被中止，未开始的主机不再执行；已写入远端的结果无法撤回。`);
      if (!ok) return;
      cancelBtn.disabled = true;
      try {
        await post(`/api/batch-tasks/${currentDetailTask}/cancel`);
        toast('已请求取消，等待任务收尾…', 'ok');
        pollDetail();
      } catch (e) {
        toast(e.message, 'err');
        cancelBtn.disabled = false;
      }
    },
  }, '取消任务');

  const detailPanel = el('div', { class: 'panel', style: { display: 'none' } },
    el('div', { class: 'panel-head' },
      el('h2', { id: 'detail-title' }, '任务详情'),
      el('span', { id: 'detail-status' }),
      el('div', { class: 'spacer' }),
      cancelBtn,
      // v0.6.3：收起时清 currentDetailTask 停轮询（此前收起后 RUNNING 任务仍每 2s 拉取）
      el('button', { class: 'btn btn-sm', onclick: () => { detailPanel.style.display = 'none'; currentDetailTask = null; } }, '收起'),
    ),
    el('div', { class: 'panel-body', id: 'detail-body' }),
  );

  // v0.3.3：轮询重渲染会重建 DOM——用集合记住展开的卡片、用缓存避免重复拉全文
  const openResults = new Set();
  const fullOutputs = new Map(); // resultId -> {stdout, stderr}

  function showDetail(taskId) {
    detailPanel.style.display = '';
    if (currentDetailTask !== taskId) {
      openResults.clear();
      fullOutputs.clear();
    }
    currentDetailTask = taskId;
    pollFails = 0; // v0.6.4：切任务重置失败计数
    pollDetail();
  }

  function fmtChars(n) {
    return n >= 2048 ? (n / 1024).toFixed(1) + ' KB' : `${n} 字符`;
  }

  function buildResultCard(r) {
    const full = fullOutputs.get(r.id) || null;
    const stdout = full ? full.stdout : r.stdout;
    const stderr = full ? full.stderr : r.stderr;
    return el('div', { class: 'result-card' + (openResults.has(r.id) ? ' open' : '') },
      el('div', {
        class: 'rc-head',
        onclick: e => {
          const card = e.currentTarget.parentElement;
          card.classList.toggle('open');
          if (card.classList.contains('open')) openResults.add(r.id);
          else openResults.delete(r.id);
        },
      },
        el('b', {}, r.hostName),
        el('span', { class: 'hint mono' }, r.hostEndpoint),
        statusBadge(r.status),
        r.exitCode !== null && r.exitCode !== undefined ? el('span', { class: `badge ${r.exitCode === 0 ? 'green' : 'red'}` }, `exit ${r.exitCode}`) : null,
        r.durationMs ? el('span', { class: 'hint' }, fmtDuration(r.durationMs)) : null,
        r.errorMsg ? el('span', { class: 'hint', style: { color: '#f85149' } }, r.errorMsg) : null,
      ),
      el('div', { class: 'rc-body' },
        stdout ? el('div', { class: 'hint' },
          r.stdoutTruncated && !full ? `stdout（预览，全文 ${fmtChars(r.stdoutLen)}）` : 'stdout') : null,
        stdout ? el('pre', { class: 'out' }, stdout) : null,
        stderr ? el('div', { class: 'hint', style: { marginTop: 8 } },
          r.stderrTruncated && !full ? `stderr（预览，全文 ${fmtChars(r.stderrLen)}）` : 'stderr') : null,
        stderr ? el('pre', { class: 'out', style: { color: '#ffadaa' } }, stderr) : null,
        ((r.stdoutTruncated || r.stderrTruncated) && !full) ? el('button', {
          class: 'btn btn-sm', style: { marginTop: 8 },
          onclick: async () => {
            try {
              fullOutputs.set(r.id, await get(`/api/batch-tasks/${currentDetailTask}/results/${r.id}`));
              pollDetail();
            } catch (e) { toast(e.message, 'err'); }
          },
        }, `查看完整输出（stdout ${fmtChars(r.stdoutLen)} / stderr ${fmtChars(r.stderrLen)}）`) : null,
        (!stdout && !stderr && !r.errorMsg) ? el('span', { class: 'hint' }, '（无输出）') : null,
      ),
    );
  }

  async function pollDetail() {
    const body = document.getElementById('detail-body');
    if (!body || currentDetailTask === null) return;
    const requestedTask = currentDetailTask;
    let task;
    try {
      task = await get(`/api/batch-tasks/${requestedTask}`);
      pollFails = 0;
    } catch (e) {
      // v0.6.4：RUNNING 任务轮询遇瞬时错误退避重试（原先一次失败即永久停摆，
      // 状态徽标一直"执行中"）；连续 5 次失败才熔断，附手动重试按钮
      pollFails++;
      if (currentDetailTask !== requestedTask) return;
      if (pollFails <= 5) {
        body.replaceChildren(el('div', { class: 'hint' }, `刷新失败（${e.message}），重试中…`));
        if (pollTimer) clearTimeout(pollTimer);
        pollTimer = setTimeout(pollDetail, Math.min(2000 * pollFails, 10000));
      } else {
        body.replaceChildren(el('div', { class: 'hint', style: { display: 'flex', gap: 8, alignItems: 'center' } },
          `刷新失败：${e.message}（已停止自动刷新）`,
          el('button', { class: 'btn btn-sm', onclick: () => { pollFails = 0; pollDetail(); } }, '重试')));
      }
      return;
    }
    // v0.6.1：await 期间视图可能已销毁（detail-title/detail-status 随 view-root 清空），迟到响应丢弃
    const title = document.getElementById('detail-title');
    const statusEl = document.getElementById('detail-status');
    if (!title || !statusEl) return;
    // v0.6.3：await 期间用户可能已切到另一个任务详情，旧任务响应不再渲染
    if (requestedTask !== currentDetailTask || task.id !== currentDetailTask) return;
    title.textContent = `任务 #${task.id} 详情`;
    statusEl.replaceChildren(statusBadge(task.status));

    const running = task.status === 'RUNNING';
    // v0.8（F12）：取消按钮状态——RUNNING 可点；已请求未收尾禁用；其余隐藏
    if (running && !task.cancelRequested) {
      cancelBtn.style.display = '';
      cancelBtn.disabled = false;
      cancelBtn.textContent = '取消任务';
    } else if (running) {
      cancelBtn.style.display = '';
      cancelBtn.disabled = true;
      cancelBtn.textContent = '取消中…';
    } else {
      cancelBtn.style.display = 'none';
    }
    body.replaceChildren(
      el('div', { class: 'chips', style: { marginBottom: 12 } },
        el('span', { class: 'badge gray' }, `共 ${task.total} 台`),
        el('span', { class: 'badge green' }, `成功 ${task.success}`),
        el('span', { class: 'badge red' }, `失败 ${task.failed}`),
        el('span', { class: 'badge yellow' }, `超时 ${task.timeout}`),
        task.cancelled ? el('span', { class: 'badge gray' }, `已取消 ${task.cancelled}`) : null,
        el('span', { class: 'badge blue' }, `超时上限 ${task.timeoutSec}s`),
        el('span', { class: 'badge gray' }, `${task.username} · ${fmtTime(task.createdAt)}`),
      ),
      el('pre', { class: 'out', style: { marginBottom: 12 } }, `# ${task.commandText}`),
      el('div', { style: { display: 'flex', flexDirection: 'column', gap: 8 } },
        task.results.map(buildResultCard)),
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
