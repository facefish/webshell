// 主机管理视图（F2）：CRUD + 连通性测试 + ACL（ADMIN）
import { get, post, put, del } from '../api.js';
import { el, toast, modal, confirmDialog } from '../ui.js';

export function render(root, api) {
  const isAdmin = api.me.role === 'ADMIN';
  const search = el('input', { class: 'inp', placeholder: '搜索…', style: { width: 200 } });
  const tableWrap = el('div', { class: 'tbl-wrap' });
  const panel = el('div', { class: 'panel', style: { margin: 0, height: '100%', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head' },
      el('h2', {}, '主机管理'),
      search,
      el('div', { class: 'spacer' }),
      el('button', { class: 'btn btn-primary', onclick: () => openForm(null) }, '+ 新增主机'),
    ),
    tableWrap,
  );
  root.append(el('div', { class: 'page' }, panel));
  let hosts = [];

  async function reload() {
    hosts = await get('/api/hosts');
    renderTable();
  }

  function renderTable() {
    const q = search.value.trim().toLowerCase();
    const list = hosts.filter(h => !q || `${h.name} ${h.hostname} ${h.groupName}`.toLowerCase().includes(q));
    tableWrap.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {},
        ['名称', '地址', '认证', '分组', '指纹(TOFU)', '录制', '所有者', '操作'].map(t => el('th', {}, t)))),
      el('tbody', {},
        list.map(h => el('tr', {},
          el('td', {}, el('b', {}, h.name), h.remark ? el('div', { class: 'hint' }, h.remark) : null),
          el('td', { class: 'mono' }, `${h.sshUsername}@${h.hostname}:${h.port}`),
          el('td', {}, el('span', { class: `badge ${h.authType === 'KEY' ? 'purple' : 'gray'}` }, h.authType === 'KEY' ? '私钥' : '密码')),
          el('td', {}, h.groupName || '-'),
          el('td', { class: 'mono', style: { fontSize: 11 } }, h.fingerprint ? h.fingerprint.slice(0, 26) + '…' : el('span', { class: 'hint' }, '未记录')),
          el('td', {}, el('span', { class: `badge ${h.allowRecording ? 'green' : 'yellow'}` }, h.allowRecording ? '开' : '关')),
          el('td', {}, h.owner),
          el('td', {},
            el('button', { class: 'btn btn-sm', onclick: () => testHost(h) }, '测试'),
            el('button', { class: 'btn btn-sm', style: { marginLeft: 6 }, onclick: () => openForm(h) }, '编辑'),
            el('button', { class: 'btn btn-sm btn-danger', style: { marginLeft: 6 }, onclick: async () => {
              if (await confirmDialog('删除主机', `确定删除主机「${h.name}」？关联的授权将被一并移除。`, true)) {
                try { await del(`/api/hosts/${h.id}`); toast('已删除', 'ok'); reload(); } catch (e) { toast(e.message, 'err'); }
              }
            } }, '删除'),
          ),
        ))),
    ));
  }

  async function testHost(h) {
    toast(`正在测试 ${h.name} …`, 'info', 1500);
    try {
      const r = await post(`/api/hosts/${h.id}/test`);
      if (r.ok) toast(`${h.name} 连接成功，指纹 ${r.fingerprint}`, 'ok', 5000);
      else toast(`${h.name} 连接失败：${r.error}`, 'err', 6000);
      reload();
    } catch (e) { toast(e.message, 'err'); }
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
    const secretRow = el('label', { class: 'fld' }, 'SSH 密码', f.secret);
    const keyRows = el('div', { style: { display: 'none' } },
      el('label', { class: 'fld' }, '私钥（PEM / OpenSSH）', f.secret),
      el('label', { class: 'fld' }, '私钥 passphrase', f.passphrase));
    f.authType.addEventListener('change', () => {
      const isKey = f.authType.value === 'KEY';
      secretRow.style.display = isKey ? 'none' : '';
      keyRows.style.display = isKey ? '' : 'none';
      f.secret.placeholder = isKey ? (isEdit ? '留空表示不修改，否则粘贴私钥' : '粘贴私钥内容') : (isEdit ? '留空表示不修改' : 'SSH 密码');
    });

    let aclWrap = el('div', {});
    if (isAdmin && isEdit) {
      get('/api/users').then(users => {
        const checks = users.filter(u => u.username !== api.me.username).map(u => {
          const cb = el('input', { type: 'checkbox', value: u.id, checked: (h.aclUserIds || []).includes(u.id) ? '' : null });
          return el('label', { class: 'host-check', style: { display: 'inline-flex' } }, cb, `${u.username}（${u.role === 'ADMIN' ? '管理员' : '用户'}）`);
        });
        aclWrap = el('div', {},
          el('div', { class: 'hint', style: { marginBottom: 6 } }, '授权用户（可连接该主机）：'),
          checks.length ? el('div', { style: { display: 'flex', flexWrap: 'wrap', gap: 8 } }, checks)
            : el('span', { class: 'hint' }, '暂无其他用户'));
      }).catch(() => {});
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
          onclick: async () => {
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
              reload();
            } catch (e) { toast(e.message, 'err'); }
          },
        }, '保存'),
      ],
    });
    if (!isEdit) f.name.focus();
  }

  reload().catch(e => toast(e.message, 'err'));
  search.addEventListener('input', renderTable);
  return {};
}
