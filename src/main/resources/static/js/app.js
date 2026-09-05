// 应用入口：登录态管理 + 导航路由
import { get, post } from './api.js';
import { el, toast, modal } from './ui.js';
import * as terminal from './views/terminal.js';
import * as hosts from './views/hosts.js';
import * as commands from './views/commands.js';
import * as batch from './views/batch.js';
import * as audit from './views/audit.js';
import * as users from './views/users.js';
import * as settings from './views/settings.js';

const state = { me: null, current: null, views: {} };
const VIEWS = [
  { key: 'terminal', label: '终端', render: terminal.render, destroy: terminal.destroy },
  { key: 'hosts', label: '主机', render: hosts.render },
  { key: 'commands', label: '命令库', render: commands.render },
  { key: 'batch', label: '批量执行', render: batch.render, destroy: batch.destroy },
  { key: 'audit', label: '审计', render: audit.render, destroy: audit.destroy },
  { key: 'users', label: '用户', render: users.render, adminOnly: true },
  { key: 'settings', label: '设置', render: settings.render, destroy: settings.destroy },
];

window.addEventListener('app:unauthorized', () => {
  state.me = null;
  showLogin();
});

function showLogin() {
  document.getElementById('app-view').classList.add('hidden');
  document.getElementById('login-view').classList.remove('hidden');
}

async function showApp(me) {
  state.me = me;
  document.getElementById('login-view').classList.add('hidden');
  document.getElementById('app-view').classList.remove('hidden');
  document.getElementById('current-user').textContent = `${me.username}（${me.role === 'ADMIN' ? '管理员' : '用户'}）`;
  document.getElementById('must-change-tip').classList.toggle('hidden', !me.mustChangePassword);

  const nav = document.getElementById('main-nav');
  nav.replaceChildren();
  for (const v of VIEWS) {
    if (v.adminOnly && me.role !== 'ADMIN') continue;
    const a = el('a', {
      onclick: () => switchView(v.key),
    }, v.label);
    a.dataset.key = v.key;
    nav.append(a);
  }
  switchView('terminal');
}

function switchView(key) {
  const view = VIEWS.find(v => v.key === key);
  if (!view) return;
  // 通知旧视图销毁（清理 WS/定时器；注意 destroy 定义在视图模块上）
  if (state.current) {
    const prev = VIEWS.find(v => v.key === state.current);
    if (prev?.destroy) prev.destroy();
  }
  state.current = key;
  document.querySelectorAll('#main-nav a').forEach(a => {
    a.classList.toggle('active', a.dataset.key === key);
  });
  const root = document.getElementById('view-root');
  root.replaceChildren();
  const api = { me: state.me, refreshMe: refreshMe };
  state.views[key] = view.render(root, api) || {};
}

async function refreshMe() {
  try {
    const me = await get('/api/me');
    if (me.authenticated) {
      state.me = me;
      document.getElementById('must-change-tip').classList.toggle('hidden', !me.mustChangePassword);
    }
  } catch { /* ignore */ }
}

// ---------- 登录（F8：支持 TOTP 两步验证） ----------
let loginStage = 'password'; // password | totp
const totpRow = document.getElementById('login-totp-row');
const rememberRow = document.getElementById('login-remember-row');

document.getElementById('login-form').addEventListener('submit', async e => {
  e.preventDefault();
  const errEl = document.getElementById('login-error');
  errEl.textContent = '';
  try {
    if (loginStage === 'totp') {
      await post('/api/login/totp', {
        code: document.getElementById('login-totp-code').value.trim(),
        rememberDevice: document.getElementById('login-remember').checked,
      });
    } else {
      const res = await post('/api/login', {
        username: document.getElementById('login-username').value.trim(),
        password: document.getElementById('login-password').value,
      });
      if (res.totpRequired) {
        loginStage = 'totp';
        totpRow.classList.remove('hidden');
        rememberRow.classList.remove('hidden');
        const pw = document.getElementById('login-password');
        pw.value = '';
        pw.placeholder = '密码已验证';
        errEl.textContent = '该账号已开启两步验证，请输入验证器动态码';
        document.getElementById('login-totp-code').focus();
        return;
      }
    }
    const full = await get('/api/me');
    await showApp(full);
    toast('登录成功', 'ok');
  } catch (err) {
    errEl.textContent = err.message || '登录失败';
    if (err.code === 'TOTP_EXPIRED') resetLoginStage();
  }
});

function resetLoginStage() {
  loginStage = 'password';
  totpRow.classList.add('hidden');
  rememberRow.classList.add('hidden');
  document.getElementById('login-totp-code').value = '';
  document.getElementById('login-password').placeholder = '';
  document.getElementById('login-username').focus();
}

// ---------- 登出 ----------
document.getElementById('btn-logout').addEventListener('click', async () => {
  try { await post('/api/logout'); } catch { /* ignore */ }
  location.reload();
});

// ---------- 修改密码 ----------
document.getElementById('btn-change-pw').addEventListener('click', () => {
  const oldPw = el('input', { class: 'inp', type: 'password', placeholder: '原密码' });
  const newPw = el('input', { class: 'inp', type: 'password', placeholder: '新密码（至少 8 位）' });
  const newPw2 = el('input', { class: 'inp', type: 'password', placeholder: '确认新密码' });
  const m = modal({
    title: '修改密码',
    body: el('div', {}, el('label', { class: 'fld' }, '原密码', oldPw),
      el('label', { class: 'fld' }, '新密码', newPw),
      el('label', { class: 'fld' }, '确认新密码', newPw2)),
    footer: [
      el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
      el('button', {
        class: 'btn btn-primary',
        onclick: async () => {
          if (!oldPw.value || !newPw.value) return toast('请填写完整', 'warn');
          if (newPw.value !== newPw2.value) return toast('两次新密码不一致', 'warn');
          if (newPw.value.length < 8) return toast('新密码至少 8 位', 'warn');
          try {
            await post('/api/me/password', { oldPassword: oldPw.value, newPassword: newPw.value });
            m.close();
            toast('密码已修改', 'ok');
            refreshMe();
          } catch (err) { toast(err.message, 'err'); }
        },
      }, '确定'),
    ],
  });
  oldPw.focus();
});

// ---------- 启动 ----------
(async () => {
  try {
    const me = await get('/api/me'); // 同时为 SPA 落下 CSRF Cookie
    if (me.authenticated) {
      await showApp(me);
    } else {
      showLogin();
      document.getElementById('login-username').focus();
    }
  } catch {
    showLogin();
  }
})();
