// 设置视图（v0.3）：双因子认证 TOTP（F8）+ 终端偏好（OSC 52，F14.2）+ 我的暂留会话（F9）
import { get, post } from '../api.js';
import { el, toast, modal, fmtTime } from '../ui.js';

let rootEl = null;

export function render(root) {
  rootEl = root;
  const page = el('div', { class: 'settings-page' });
  page.append(
    buildTotpSection(),
    buildPrefsSection(),
    buildParkedSection(),
  );
  root.append(page);
  return {};
}

export function destroy() { rootEl = null; }

// ---------- F8：双因子认证 ----------
function buildTotpSection() {
  const sec = el('div', { class: 'settings-sec' },
    el('h3', {}, '双因子认证（TOTP）'),
    el('p', { class: 'hint', style: { margin: '0 0 10px' } },
      '开启后登录需输入验证器动态码（Google Authenticator 等）。密钥加密存储，请务必备份恢复码。'));
  const body = el('div', {});
  sec.append(body);

  (async () => {
    try {
      const st = await get('/api/me/totp');
      body.replaceChildren(st.enabled ? renderEnabled(body) : renderDisabled(body));
    } catch (e) {
      body.replaceChildren(el('p', { class: 'hint' }, '加载失败：' + e.message));
    }
  })();
  return sec;
}

function renderEnabled(body) {
  return el('div', {},
    el('div', { class: 'row' },
      el('span', { class: 'badge green' }, '已开启'),
      el('button', {
        class: 'btn btn-danger btn-sm',
        onclick: () => disableFlow(body),
      }, '关闭两步验证')),
  );
}

function renderDisabled(body) {
  return el('div', { class: 'row' },
    el('span', { class: 'badge gray' }, '未开启'),
    el('button', {
      class: 'btn btn-primary btn-sm',
      onclick: () => setupFlow(body),
    }, '开启两步验证'));
}

async function setupFlow(body) {
  let setup;
  try {
    setup = await post('/api/me/totp/setup');
  } catch (e) { return toast(e.message, 'err'); }

  const code = el('input', { class: 'inp', inputmode: 'numeric', placeholder: '输入 6 位动态码', maxlength: 6 });
  const qrBox = el('div', { class: 'qr-box' });
  try {
    if (typeof window.qrcode === 'function') {
      const qr = window.qrcode(0, 'M');
      qr.addData(setup.otpauth);
      qr.make();
      qrBox.innerHTML = qr.createSvgTag({ cellSize: 4, margin: 2 });
    } else {
      qrBox.append(el('p', { class: 'hint' }, '（二维码组件未加载，可手动输入密钥）'));
    }
  } catch { qrBox.append(el('p', { class: 'hint' }, '二维码渲染失败，请手动输入密钥')); }

  const m = modal({
    title: '开通两步验证',
    wide: true,
    body: el('div', {},
      el('div', { class: 'row', style: { alignItems: 'flex-start', gap: '18px' } },
        qrBox,
        el('div', { style: { flex: 1, minWidth: 0 } },
          el('p', { class: 'hint', style: { marginTop: 0 } }, '1. 用验证器 App 扫码；无法扫码时手动输入密钥：'),
          el('div', { class: 'mono-secret' }, setup.secret),
          el('p', { class: 'hint' }, '2. 输入 App 显示的 6 位动态码完成开通：'),
          code)),
    ),
    footer: [
      el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
      el('button', {
        class: 'btn btn-primary',
        // v0.6.8：请求期间禁用——双击会提交两次 enable，第二次报"已开启"
        // 且错误 toast 叠在恢复码弹窗上，极易被误读为开通失败
        onclick: async e => {
          const btn = e.currentTarget;
          if (btn.disabled) return;
          btn.disabled = true;
          try {
            const res = await post('/api/me/totp/enable', { code: code.value.trim() });
            m.close();
            showRecoveryCodes(res.recoveryCodes || []);
            // v0.6.11：重渲染挂在既有的 .settings-page 容器内——直接 replaceChildren(rootEl)
            // 会丢掉布局包装 div，开通后页面变成全宽无间距
            const page = rootEl?.querySelector('.settings-page');
            if (page) page.replaceChildren(buildTotpSection(), buildPrefsSection(), buildParkedSection());
          } catch (e2) { toast(e2.message, 'err'); }
          finally { btn.disabled = false; }
        },
      }, '验证并开启'),
    ],
  });
  code.focus();
}

function showRecoveryCodes(codes) {
  // v0.6.8：persistent——恢复码仅显示一次且无重新生成入口，误点遮罩/ESC 关闭即永久丢失，
  // 只能通过「我已保存」按钮关闭
  const m = modal({
    title: '请保存恢复码（仅显示这一次）',
    wide: true,
    persistent: true,
    body: el('div', {},
      el('p', { class: 'hint', style: { marginTop: 0 } },
        '无法使用验证器时，可用恢复码替代动态码登录；每个仅可用一次。请离线妥善保存。'),
      el('div', { class: 'recovery-grid mono-secret' },
        codes.map(c => el('div', {}, c)))),
    footer: [el('button', { class: 'btn btn-primary', onclick: () => m.close() }, '我已保存')],
  });
}

async function disableFlow(body) {
  const code = el('input', { class: 'inp', inputmode: 'numeric', placeholder: '当前 6 位动态码', maxlength: 6 });
  const m = modal({
    title: '关闭两步验证',
    body: el('div', {},
      el('p', { class: 'hint', style: { marginTop: 0 } }, '关闭后登录仅需密码。请输入当前动态码确认：'),
      code),
    footer: [
      el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
      el('button', {
        class: 'btn btn-danger',
        onclick: async e => {
          const btn = e.currentTarget; // v0.6.8：请求期间禁用，防双击重复提交
          if (btn.disabled) return;
          btn.disabled = true;
          try {
            await post('/api/me/totp/disable', { code: code.value.trim() });
            m.close();
            toast('两步验证已关闭', 'ok');
            body.replaceChildren(renderDisabled(body));
          } catch (e2) { toast(e2.message, 'err'); }
          finally { btn.disabled = false; }
        },
      }, '确认关闭'),
    ],
  });
  code.focus();
}

// ---------- F14.2：终端偏好 ----------
function buildPrefsSection() {
  const osc52 = localStorage.getItem('webshell-osc52') === '1';
  const cb = el('input', {
    type: 'checkbox',
    onchange: e => {
      localStorage.setItem('webshell-osc52', e.target.checked ? '1' : '0');
      toast(e.target.checked ? '已允许远端写剪贴板（需每次确认）' : '已禁止远端写剪贴板', 'ok');
    },
  });
  if (osc52) cb.checked = true;
  return el('div', { class: 'settings-sec' },
    el('h3', {}, '终端偏好'),
    el('label', { class: 'row', style: { cursor: 'pointer', alignItems: 'center' } },
      cb,
      el('span', {}, '允许远端写剪贴板（OSC 52）'),
      el('span', { class: 'hint' }, '——远端程序请求复制时弹出确认，确认后才写入本机剪贴板；默认关闭')),
  );
}

// ---------- F9：我的暂留会话 ----------
function buildParkedSection() {
  const sec = el('div', { class: 'settings-sec' },
    el('h3', {}, '我的暂留会话'),
    el('p', { class: 'hint', style: { margin: '0 0 10px' } },
      '终端连接断开后，服务端将 SSH 会话暂留一段时间（默认 5 分钟），期间可回终端页恢复现场。'),
  );
  const list = el('div', {});
  sec.append(list);
  refreshParked(list);
  return sec;
}

async function refreshParked(box) {
  try {
    const data = await get('/api/sessions/parked');
    const items = data.items || [];
    if (!items.length) {
      box.replaceChildren(el('p', { class: 'hint', style: { margin: 0 } }, '当前没有暂留中的会话'));
      return;
    }
    box.replaceChildren(...items.map(s => el('div', { class: 'row parked-row' },
      el('span', {}, `#${s.id} ${s.hostName}`),
      el('span', { class: 'hint' }, `开始于 ${fmtTime(s.startedAt)}`),
      el('span', { class: 'spacer' }),
      el('button', {
        class: 'btn btn-sm btn-danger',
        onclick: async () => {
          try {
            await post(`/api/sessions/${s.id}/close`);
            toast('会话已终止', 'ok');
            refreshParked(box);
          } catch (e) { toast(e.message, 'err'); }
        },
      }, '终止'),
    )));
  } catch (e) {
    box.replaceChildren(el('p', { class: 'hint', style: { margin: 0 } }, '加载失败：' + e.message));
  }
}
