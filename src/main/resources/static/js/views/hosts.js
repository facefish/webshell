// 主机管理视图（F2）：CRUD + 连通性测试 + ACL（ADMIN）+ 批量导入/导出/巡检（F10，v0.5）
import { get, post, put, del } from '../api.js';
import { el, toast, modal, confirmDialog, debounce } from '../ui.js';

export function render(root, api) {
  const isAdmin = api.me.role === 'ADMIN';
  const search = el('input', { class: 'inp', placeholder: '搜索…', style: { width: 200 } });
  const tableWrap = el('div', { class: 'tbl-wrap' });
  // v0.6.4：巡检期间禁用防重复提交（同步长请求，原先可连点导致重复建 SSH 连接）
  const checkBtn = el('button', { class: 'btn', onclick: checkSelected }, '批量测试');
  const panel = el('div', { class: 'panel', style: { margin: 0, height: '100%', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head' },
      el('h2', {}, '主机管理'),
      search,
      el('div', { class: 'spacer' }),
      checkBtn,
      isAdmin ? el('button', { class: 'btn', style: { marginLeft: 6 }, onclick: openImport }, '导入') : null,
      isAdmin ? el('button', { class: 'btn', style: { marginLeft: 6 }, onclick: exportHosts }, '导出') : null,
      el('button', { class: 'btn btn-primary', style: { marginLeft: 6 }, onclick: () => openForm(null) }, '+ 新增主机'),
    ),
    tableWrap,
  );
  root.append(el('div', { class: 'page' }, panel));
  let hosts = [];
  const selected = new Set();

  async function reload() {
    hosts = await get('/api/hosts');
    // v0.6.4：清理已不存在的主机 id（他人删除后 selected 集合会残留，参与下次批量巡检请求）
    const alive = new Set(hosts.map(h => h.id));
    for (const id of [...selected]) if (!alive.has(id)) selected.delete(id);
    renderTable();
  }

  function renderTable() {
    const q = search.value.trim().toLowerCase();
    const list = hosts.filter(h => !q || `${h.name} ${h.hostname} ${h.groupName}`.toLowerCase().includes(q));
    const allChecked = list.length > 0 && list.every(h => selected.has(h.id));
    tableWrap.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {},
        el('th', { style: { width: 28 } }, el('input', {
          type: 'checkbox', checked: allChecked ? '' : null,
          onchange: e => {
            if (e.target.checked) list.forEach(h => selected.add(h.id));
            else list.forEach(h => selected.delete(h.id));
            renderTable();
          },
        })),
        ['名称', '地址', '认证', '分组', '状态', '指纹(TOFU)', '录制', '所有者', '操作'].map(t => el('th', {}, t)))),
      el('tbody', {},
        list.map(h => el('tr', {},
          el('td', {}, el('input', {
            type: 'checkbox', checked: selected.has(h.id) ? '' : null,
            onchange: e => { e.target.checked ? selected.add(h.id) : selected.delete(h.id); },
          })),
          el('td', {}, el('b', {}, h.name),
            h.remark ? el('div', { class: 'hint' }, h.remark) : null,
            h.hasCredential === false ? el('div', { style: { marginTop: 2 } }, el('span', { class: 'badge yellow' }, '未设凭据')) : null),
          el('td', { class: 'mono' }, `${h.sshUsername}@${h.hostname}:${h.port}`),
          el('td', {}, el('span', { class: `badge ${h.authType === 'KEY' ? 'purple' : 'gray'}` }, h.authType === 'KEY' ? '私钥' : '密码')),
          el('td', {}, h.groupName || '-'),
          el('td', {}, h.lastCheckStatus
            ? el('span', {
                class: `badge ${h.lastCheckStatus === 'UP' ? 'green' : 'red'}`,
                title: h.lastCheckAt ? `巡检于 ${new Date(h.lastCheckAt).toLocaleString()}` : '',
              }, h.lastCheckStatus)
            : el('span', { class: 'badge gray', title: '从未巡检，可勾选后点「批量测试」' }, '未检')),
          el('td', { class: 'mono', style: { fontSize: 11 } }, h.fingerprint ? h.fingerprint.slice(0, 26) + '…' : el('span', { class: 'hint' }, '未记录')),
          el('td', {}, el('span', { class: `badge ${h.allowRecording ? 'green' : 'yellow'}` }, h.allowRecording ? '开' : '关')),
          el('td', {}, h.owner),
          // v0.5.2：修改/删除仅限主机所有者或管理员（后端 getOwnedHost 强制）；被授权用户保留测试
          el('td', {},
            el('button', { class: 'btn btn-sm', onclick: e => testHost(h, e.currentTarget) }, '测试'),
            h.mine === false ? null : el('button', { class: 'btn btn-sm', style: { marginLeft: 6 }, onclick: () => openForm(h) }, '编辑'),
            h.mine === false ? null : el('button', { class: 'btn btn-sm btn-danger', style: { marginLeft: 6 }, onclick: async () => {
              if (await confirmDialog('删除主机', `确定删除主机「${h.name}」？关联的授权将被一并移除。`, true)) {
                try { await del(`/api/hosts/${h.id}`); toast('已删除', 'ok'); reload().catch(e => toast(e.message, 'err')); } catch (e) { toast(e.message, 'err'); }
              }
            } }, '删除'),
          ),
        ))),
    ));
  }

  async function testHost(h, btn) {
    if (btn) { btn.disabled = true; btn.textContent = '测试中…'; } // v0.6.4：防重复点击
    toast(`正在测试 ${h.name} …`, 'info', 1500);
    try {
      const r = await post(`/api/hosts/${h.id}/test`);
      if (r.ok) toast(`${h.name} 连接成功，指纹 ${r.fingerprint}`, 'ok', 5000);
      else toast(`${h.name} 连接失败：${r.error}`, 'err', 6000);
      reload().catch(e => toast(e.message, 'err'));
    } catch (e) { toast(e.message, 'err'); }
    finally { if (btn) { btn.disabled = false; btn.textContent = '测试'; } }
  }

  // ---------- F10（v0.5）：批量巡检 / 导出 / 导入 ----------

  async function checkSelected() {
    const ids = [...selected];
    if (!ids.length) { toast('请先勾选要巡检的主机', 'err'); return; }
    checkBtn.disabled = true; // v0.6.4：巡检期间禁用按钮，防重复执行
    checkBtn.textContent = `巡检中（${ids.length} 台）…`;
    try {
      const rs = await post('/api/hosts/check', { hostIds: ids });
      const up = rs.filter(r => r.ok).length;
      const down = rs.length - up;
      toast(`巡检完成：UP ${up} / DOWN ${down}`, down === 0 ? 'ok' : 'err', 6000);
      selected.clear();
      reload().catch(e => toast(e.message, 'err'));
    } catch (e) { toast(e.message, 'err'); }
    finally { checkBtn.disabled = false; checkBtn.textContent = '批量测试'; }
  }

  async function exportHosts() {
    try {
      const res = await fetch('/api/hosts/export');
      if (!res.ok) {
        let data = {}; try { data = await res.json(); } catch { /* 空响应 */ }
        if (res.status === 401) window.dispatchEvent(new CustomEvent('app:unauthorized'));
        throw new Error((data && data.message) || `HTTP ${res.status}`);
      }
      const blob = await res.blob();
      const a = el('a', { href: URL.createObjectURL(blob), download: 'webshell-hosts.csv' });
      document.body.append(a); a.click(); a.remove(); URL.revokeObjectURL(a.href);
      toast('已导出主机清单（不含凭据）', 'ok');
    } catch (e) { toast(e.message, 'err'); }
  }

  function openImport() {
    const file = el('input', { type: 'file', accept: '.csv,text/csv' });
    const reportWrap = el('div', {});
    const applyBtn = el('button', {
      class: 'btn btn-primary', disabled: '',
      onclick: async () => {
        applyBtn.disabled = true;
        try {
          const r = await post('/api/hosts/import', { csv: file._csvText, dryRun: false });
          toast(`导入完成：新建 ${r.createCount}、更新 ${r.updateCount}、失败 ${r.errorCount}`, r.errorCount ? 'info' : 'ok', 6000);
          m.close();
          reload().catch(e => toast(e.message, 'err'));
        } catch (e) { toast(e.message, 'err'); applyBtn.disabled = false; }
      },
    }, '确认导入');
    file.addEventListener('change', async () => {
      const f = file.files[0];
      if (!f) return;
      applyBtn.disabled = true;
      reportWrap.replaceChildren(el('p', { class: 'hint' }, '校验中…'));
      try {
        file._csvText = await f.text();
        const r = await post('/api/hosts/import', { csv: file._csvText, dryRun: true });
        renderReport(r);
        if (r.okCount > 0) applyBtn.disabled = false;
      } catch (e) {
        reportWrap.replaceChildren(el('p', { class: 'hint', style: { color: 'var(--red)' } }, `无法导入：${e.message}`));
      }
    });
    function renderReport(r) {
      reportWrap.replaceChildren(
        el('p', { style: { margin: '0 0 8px' } },
          `共 ${r.total} 行：`,
          el('span', { class: 'badge green' }, `可导入 ${r.okCount}`),
          ' ',
          el('span', { class: 'badge red' }, `错误 ${r.errorCount}`),
          `（新建 ${r.createCount} / 更新 ${r.updateCount}）`),
        r.rows.length ? el('table', { class: 'tbl', style: { maxHeight: 260, overflow: 'auto', display: 'block' } },
          el('thead', {}, el('tr', {}, ['行', '结果', '动作', '说明'].map(t => el('th', {}, t)))),
          el('tbody', {}, r.rows.map(row => el('tr', {},
            el('td', {}, String(row.line)),
            el('td', {}, el('span', { class: `badge ${row.ok ? 'green' : 'red'}` }, row.ok ? 'OK' : '错误')),
            el('td', {}, row.action === 'CREATE' ? '新建' : row.action === 'UPDATE' ? '更新' : '-'),
            el('td', { class: 'hint' }, row.reason || ''),
          ))),
        ) : el('p', { class: 'hint' }, '（无数据行）'),
      );
    }
    const m = modal({
      title: '导入主机（CSV）',
      body: el('div', {},
        el('p', { class: 'hint', style: { marginTop: 0 } },
          '格式与「导出」的 CSV 相同（表头：name,hostname,port,ssh_username,auth_type,group_name,remark）。',
          el('br'), '已存在的主机（地址+端口+用户名相同）仅更新非凭据字段；',
          el('b', {}, '凭据不会随 CSV 导入'), '，新建的主机导入后请逐台补填。'),
        el('label', { class: 'fld' }, '选择 CSV 文件', file),
        el('div', { style: { marginTop: 10 } }, reportWrap),
      ),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        applyBtn,
      ],
    });
  }

  function openForm(h) {
    const isEdit = !!h;
    const f = {
      name: el('input', { class: 'inp', value: h?.name || '' }),
      hostname: el('input', { class: 'inp', value: h?.hostname || '', placeholder: 'IP 或域名' }),
      port: el('input', { class: 'inp', type: 'number', value: h?.port || 22 }),
      sshUsername: el('input', { class: 'inp', value: h?.sshUsername || '', placeholder: 'root' }),
      authType: el('select', { class: 'inp' },
        el('option', { value: 'PASSWORD' }, '密码'),
        el('option', { value: 'KEY', selected: h?.authType === 'KEY' ? '' : null }, '私钥')),
      secret: el('input', { class: 'inp', type: 'password', placeholder: isEdit ? '留空表示不修改' : 'SSH 密码' }),
      passphrase: el('input', { class: 'inp', type: 'password', placeholder: '私钥 passphrase（可空）' }),
      groupName: el('input', { class: 'inp', value: h?.groupName || '' }),
      remark: el('input', { class: 'inp', value: h?.remark || '' }),
      allowRecording: el('input', { type: 'checkbox', checked: h ? (h.allowRecording ? '' : null) : '' }),
    };
    const secretRow = el('label', { class: 'fld' }, 'SSH 密码');
    const keyLabel = el('label', { class: 'fld' }, '私钥（PEM / OpenSSH）');
    const keyRows = el('div', { style: { display: 'none' } },
      keyLabel,
      el('label', { class: 'fld' }, '私钥 passphrase', f.passphrase));
    const syncAuthType = () => {
      const isKey = f.authType.value === 'KEY';
      secretRow.style.display = isKey ? 'none' : '';
      keyRows.style.display = isKey ? '' : 'none';
      // 同一个输入框只能挂载一处：按认证方式移动到对应标签下（修复密码模式下输入框被移入隐藏区）
      (isKey ? keyLabel : secretRow).append(f.secret);
      f.secret.placeholder = isKey ? (isEdit ? '留空表示不修改，否则粘贴私钥' : '粘贴私钥内容') : (isEdit ? '留空表示不修改' : 'SSH 密码');
    };
    f.authType.addEventListener('change', syncAuthType);
    // v0.6.3：modal 打开时按当前 authType 同步一次可见性——此前只挂 change 事件，
    // 编辑私钥主机时密码框/私钥区初始显示错位，须手动切换才能恢复
    syncAuthType();

    // ACL 复选框容器：modal body 已挂载此节点，回调里必须 replaceChildren 而非重新赋值，
    // 否则新节点永远进不了 DOM，且保存时读到的是弹窗打开瞬间的旧快照（v0.5.3 修复）
    const aclWrap = el('div', {});
    // v0.6.4：用户列表加载失败时阻断保存——原先 catch 静默吞掉后 ACL 区为空，
    // 保存会提交 aclUserIds=[] 把该主机原有授权全部静默清空
    let aclLoadFailed = false;
    if (isAdmin && isEdit) {
      aclLoadFailed = true;
      get('/api/users').then(users => {
        aclLoadFailed = false;
        const checks = users.filter(u => u.username !== api.me.username).map(u => {
          const cb = el('input', { type: 'checkbox', value: u.id, checked: (h.aclUserIds || []).includes(u.id) ? '' : null });
          return el('label', { class: 'host-check', style: { display: 'inline-flex' } }, cb, `${u.username}（${u.role === 'ADMIN' ? '管理员' : '用户'}）`);
        });
        aclWrap.replaceChildren(
          el('div', { class: 'hint', style: { marginBottom: 6 } }, '授权用户（可连接该主机）：'),
          checks.length ? el('div', { style: { display: 'flex', flexWrap: 'wrap', gap: 8 } }, checks)
            : el('span', { class: 'hint' }, '暂无其他用户'));
      }).catch(() => {
        aclWrap.replaceChildren(el('div', { class: 'hint', style: { color: 'var(--red)' } },
          '用户列表加载失败，保存已被阻止（避免误清空已有授权），请关闭弹窗后重试。'));
      });
    }

    const m = modal({
      title: isEdit ? `编辑主机：${h.name}` : '新增主机',
      wide: false,
      body: el('div', {},
        el('div', { class: 'form-row' },
          el('label', { class: 'fld' }, '名称', f.name),
          el('label', { class: 'fld' }, '分组', f.groupName)),
        el('div', { class: 'form-row' },
          el('label', { class: 'fld' }, '主机地址', f.hostname),
          el('label', { class: 'fld' }, '端口', f.port)),
        el('div', { class: 'form-row' },
          el('label', { class: 'fld' }, 'SSH 用户名', f.sshUsername),
          el('label', { class: 'fld' }, '认证方式', f.authType)),
        secretRow,
        keyRows,
        el('label', { class: 'fld' }, '备注', f.remark),
        el('label', { style: { display: 'flex', gap: 8, alignItems: 'center', cursor: 'pointer' } }, f.allowRecording, '允许会话录制（审计回放）'),
        isAdmin ? aclWrap : null),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        el('button', {
          class: 'btn btn-primary',
          onclick: async e => {
            // v0.6.4：ACL 用户列表未加载成功时阻止保存（提交空 aclUserIds 会清空全部授权）
            if (isAdmin && isEdit && aclLoadFailed) {
              return toast('用户列表未加载成功，暂不能保存（防止误清空主机授权）', 'err');
            }
            // v0.6.11：请求期间禁用——双击会创建两台重复主机
            const btn = e.currentTarget;
            if (btn.disabled) return;
            btn.disabled = true;
            const body = {
              name: f.name.value.trim(),
              hostname: f.hostname.value.trim(),
              port: parseInt(f.port.value) || 22,
              sshUsername: f.sshUsername.value.trim(),
              authType: f.authType.value,
              secret: f.secret.value || null,
              keyPassphrase: f.passphrase.value || null,
              allowRecording: f.allowRecording.checked,
              groupName: f.groupName.value.trim(),
              remark: f.remark.value.trim(),
              aclUserIds: isAdmin && isEdit
                ? [...aclWrap.querySelectorAll('input[type=checkbox]:checked')].map(c => parseInt(c.value))
                : undefined,
            };
            try {
              if (isEdit) await put(`/api/hosts/${h.id}`, body);
              else await post('/api/hosts', body);
              m.close();
              toast(isEdit ? '已保存' : '已添加', 'ok');
              reload().catch(e => toast(e.message, 'err'));
            } catch (e) { toast(e.message, 'err'); }
            finally { btn.disabled = false; }
          },
        }, '保存'),
      ],
    });
    if (!isEdit) f.name.focus();
  }

  reload().catch(e => toast(e.message, 'err'));
  // v0.6.5：搜索防抖——原先每键全量重建表格，主机多时输入卡顿
  search.addEventListener('input', debounce(renderTable, 250));
  return {};
}
