// 用户管理视图（仅 ADMIN）
import { get, post, put } from '../api.js';
import { el, toast, modal, fmtTime, confirmDialog } from '../ui.js';

export function render(root, api) {
  const tableWrap = el('div', { class: 'tbl-wrap' });
  const panel = el('div', { class: 'panel', style: { margin: 0, height: '100%', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head' },
      el('h2', {}, '用户管理'),
      el('span', { class: 'hint' }, 'USER 角色需在主机编辑中授权后才能连接对应主机'),
      el('div', { class: 'spacer' }),
      el('button', { class: 'btn btn-primary', onclick: openCreate }, '+ 新增用户'),
    ),
    tableWrap,
  );
  root.append(el('div', { class: 'page' }, panel));

  async function reload() {
    const users = await get('/api/users');
    tableWrap.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {}, ['用户名', '角色', '状态', '2FA', '创建时间', '操作'].map(t => el('th', {}, t)))),
      el('tbody', {},
        users.map(u => el('tr', {},
          el('td', {}, el('b', {}, u.username), u.username === api.me.username ? el('span', { class: 'badge blue', style: { marginLeft: 6 } }, '当前') : null),
          el('td', {}, el('span', { class: `badge ${u.role === 'ADMIN' ? 'purple' : 'gray'}` }, u.role === 'ADMIN' ? '管理员' : '用户')),
          el('td', {}, el('span', { class: `badge ${u.enabled ? 'green' : 'red'}` }, u.enabled ? '启用' : '停用')),
          el('td', {}, u.totpEnabled
            ? el('span', { class: 'badge green' }, '已开启')
            : el('span', { class: 'badge gray' }, '未开启')),
          el('td', { class: 'hint' }, fmtTime(u.createdAt)),
          el('td', {},
            el('button', { class: 'btn btn-sm', onclick: () => openEdit(u) }, '编辑'),
            u.totpEnabled ? el('button', {
              class: 'btn btn-sm', style: { marginLeft: 6 },
              onclick: async () => {
                const ok = await confirmDialog('重置两步验证',
                  `确定重置 ${u.username} 的两步验证？其已保存的恢复码将全部失效。`, true);
                if (!ok) return;
                try {
                  await post(`/api/users/${u.id}/totp/reset`);
                  toast('已重置该用户的两步验证', 'ok');
                  reload().catch(e => toast(e.message, 'err'));
                } catch (e) { toast(e.message, 'err'); }
              },
            }, '重置2FA') : null,
            u.username !== api.me.username ? el('button', {
              class: `btn btn-sm ${u.enabled ? 'btn-danger' : ''}`, style: { marginLeft: 6 },
              onclick: async () => {
                // v0.6.8：停用/启用加二次确认——停用另一个管理员是单击即锁人的高危操作
                const ok = await confirmDialog(u.enabled ? '停用用户' : '启用用户',
                  u.enabled
                    ? `确定停用 ${u.username}？停用后该账号无法登录，其在线会话与终端连接将被立即强制下线。`
                    : `确定启用 ${u.username}？`,
                  u.enabled);
                if (!ok) return;
                try {
                  await put(`/api/users/${u.id}`, { enabled: !u.enabled });
                  toast(u.enabled ? '已停用' : '已启用', 'ok');
                  reload().catch(e => toast(e.message, 'err'));
                } catch (e) { toast(e.message, 'err'); }
              },
            }, u.enabled ? '停用' : '启用') : null,
          ),
        ))),
    ));
  }

  function openCreate() {
    const username = el('input', { class: 'inp' });
    const password = el('input', { class: 'inp', type: 'password', placeholder: '至少 8 位' });
    const role = el('select', { class: 'inp' },
      el('option', { value: 'USER' }, '用户'),
      el('option', { value: 'ADMIN' }, '管理员'));
    const m = modal({
      title: '新增用户',
      body: el('div', {},
        el('label', { class: 'fld' }, '用户名', username),
        el('label', { class: 'fld' }, '初始密码', password),
        el('label', { class: 'fld' }, '角色', role)),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        el('button', {
          class: 'btn btn-primary',
          onclick: async e => {
            // v0.6.5：前端先拦一道（与后端校验一致），避免一次失败往返才见提示
            if (!username.value.trim()) return toast('用户名不能为空', 'warn');
            if (password.value.length < 8) return toast('初始密码至少 8 位', 'warn');
            // v0.6.11：请求期间禁用，双击防重
            const btn = e.currentTarget;
            if (btn.disabled) return;
            btn.disabled = true;
            try {
              await post('/api/users', { username: username.value.trim(), password: password.value, role: role.value });
              m.close(); toast('已创建', 'ok'); reload().catch(e => toast(e.message, 'err'));
            } catch (e) { toast(e.message, 'err'); }
            finally { btn.disabled = false; }
          },
        }, '创建'),
      ],
    });
    username.focus();
  }

  function openEdit(u) {
    const password = el('input', { class: 'inp', type: 'password', placeholder: '留空表示不修改' });
    const role = el('select', { class: 'inp' },
      el('option', { value: 'USER', selected: u.role === 'USER' ? '' : null }, '用户'),
      el('option', { value: 'ADMIN', selected: u.role === 'ADMIN' ? '' : null }, '管理员'));
    const m = modal({
      title: `编辑用户：${u.username}`,
      body: el('div', {},
        el('label', { class: 'fld' }, '重置密码（可选）', password),
        el('label', { class: 'fld' }, '角色', role)),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        el('button', {
          class: 'btn btn-primary',
          onclick: async () => {
            // v0.6.5：填了新密码才校验长度（留空=不修改），与后端一致
            if (password.value && password.value.length < 8) return toast('新密码至少 8 位', 'warn');
            try {
              await put(`/api/users/${u.id}`, {
                password: password.value || undefined,
                role: u.username === api.me.username ? undefined : role.value,
              });
              m.close(); toast('已保存', 'ok'); reload().catch(e => toast(e.message, 'err'));
            } catch (e) { toast(e.message, 'err'); }
          },
        }, '保存'),
      ],
    });
  }

  reload().catch(e => toast(e.message, 'err'));
  return {};
}
