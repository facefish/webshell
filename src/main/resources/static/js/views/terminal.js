// 终端视图：主机卡片 + 多标签 xterm + WS 透传 + 命令快捷面板（F3/F5.3）
import { get, post } from '../api.js';
import { el, toast, modal, esc } from '../ui.js';

const tabs = new Map(); // key -> {hostId, name, term, fit, ws, pane, overlay, pingTimer, ro, closed}
let activeKey = null;
let root = null;
let cmdList = [];
let cmdSearch = '';
let execAfterInsert = false; // "插入并执行"开关（会话内记忆，F5.3）

const ERROR_TEXT = {
  AUTH_FAILED: '认证失败：SSH 用户名或密码/私钥不正确',
  HOSTKEY_CHANGED: '主机公钥指纹变更，连接已拒绝（可能的中间人攻击）',
  TARGET_NOT_ALLOWED: '目标地址被安全策略拒绝',
  HOST_UNREACHABLE: '无法连接目标主机（网络不通/端口未开放/超时）',
  KEY_INVALID: '私钥无法解析或 passphrase 错误',
  HOST_NOT_FOUND: '主机不存在',
  FORBIDDEN: '无权访问该主机',
};

export function render(rootEl, api) {
  root = rootEl;
  const layout = el('div', { class: 'term-layout' });
  layout.append(buildSidebar(), buildMain());
  rootEl.append(layout);
  loadHosts();
  loadCommands();
  return {};
}

export function destroy() {
  for (const [, t] of tabs) closeTab(t, true);
  tabs.clear();
  activeKey = null;
}

// ---------- 侧栏 ----------
function buildSidebar() {
  const sidebar = el('div', { class: 'term-sidebar' });
  sidebar.append(
    el('div', { class: 'section' },
      el('div', { class: 'sec-title' }, '主机',
        el('span', { class: 'hint' }, '点击连接')),
      el('input', {
        class: 'inp', placeholder: '搜索主机…', style: { margin: '0 10px 6px', width: 'calc(100% - 20px)' },
        oninput: e => { renderHostList(e.target.value.trim().toLowerCase()); },
      }),
      el('div', { class: 'host-list', id: 'host-list' }),
    ),
    el('div', { class: 'cmd-palette section' },
      el('div', { class: 'sec-title' }, '命令快捷面板',
        el('label', {
          style: { display: 'flex', gap: '4px', cursor: 'pointer', alignItems: 'center' },
        },
          el('input', {
            type: 'checkbox', checked: execAfterInsert,
            onchange: e => { execAfterInsert = e.target.checked; },
          }),
          '插入并执行')),
      el('input', {
        class: 'inp', placeholder: '搜索命令…', style: { margin: '0 10px 6px', width: 'calc(100% - 20px)' },
        oninput: e => { cmdSearch = e.target.value.trim().toLowerCase(); renderCmdList(); },
      }),
      el('div', { class: 'cmd-list', id: 'cmd-list' }),
    ),
  );
  return sidebar;
}

async function loadHosts() {
  try {
    const hosts = await get('/api/hosts');
    root.dataset.hosts = JSON.stringify(hosts);
    renderHostList('');
  } catch (e) { toast(e.message, 'err'); }
}

function renderHostList(filter) {
  const box = document.getElementById('host-list');
  if (!box) return;
  let hosts = [];
  try { hosts = JSON.parse(root.dataset.hosts || '[]'); } catch { /* */ }
  box.replaceChildren();
  const groups = new Map();
  for (const h of hosts) {
    if (filter && !(`${h.name} ${h.hostname}`.toLowerCase().includes(filter))) continue;
    const g = h.groupName || '默认分组';
    if (!groups.has(g)) groups.set(g, []);
    groups.get(g).push(h);
  }
  for (const [g, list] of groups) {
    box.append(el('div', { class: 'hint', style: { padding: '6px 4px 2px' } }, g));
    for (const h of list) {
      box.append(el('div', {
        class: 'host-card',
        onclick: () => openTerminal(h),
      },
        el('div', { class: 'hname' }, h.name),
        el('div', { class: 'hmeta' }, `${h.sshUsername}@${h.hostname}:${h.port}`),
        !h.allowRecording ? el('span', { class: 'badge yellow', style: { marginTop: '4px' } }, '录制已关') : null,
      ));
    }
  }
  if (!box.children.length) box.append(el('div', { class: 'hint', style: { padding: '8px' } }, '无匹配主机'));
}

async function loadCommands() {
  try {
    cmdList = await get('/api/commands');
    renderCmdList();
  } catch { /* */ }
}

function renderCmdList() {
  const box = document.getElementById('cmd-list');
  if (!box) return;
  box.replaceChildren();
  const list = cmdList.filter(c =>
    !cmdSearch || `${c.name} ${c.content}`.toLowerCase().includes(cmdSearch));
  for (const c of list) {
    box.append(el('div', {
      class: 'cmd-item',
      onclick: () => useCommand(c),
      title: c.content,
    },
      el('div', { class: 'cname' }, c.name,
        el('span', { class: `badge ${c.shared ? 'blue' : 'gray'}`, style: { marginLeft: '6px' } }, c.shared ? '共享' : '个人')),
      el('div', { class: 'cpreview' }, c.content.replace(/\n/g, ' ⏎ ')),
    ));
  }
  if (!list.length) box.append(el('div', { class: 'hint', style: { padding: '8px' } }, '暂无命令（可在"命令库"页添加）'));
}

// ---------- 命令快捷发送（F5.2/F5.3） ----------
function useCommand(c) {
  const key = activeKey;
  const tab = key && tabs.get(key);
  if (!tab || tab.closed) return toast('请先连接一台主机', 'warn');

  const inputs = new Map();
  const body = el('div', {},
    el('p', { class: 'hint' }, `命令：${c.content}`),
    (c.placeholders || []).map(name =>
      el('label', { class: 'fld' }, `{{${name}}}`,
        (() => {
          const inp = el('input', { class: 'inp', placeholder: `填写 ${name}` });
          inputs.set(name, inp);
          return inp;
        })()),
    ),
    el('label', { style: { display: 'flex', gap: '6px', alignItems: 'center', cursor: 'pointer' } },
      (() => {
        const cb = el('input', { type: 'checkbox', checked: execAfterInsert });
        cb.addEventListener('change', e => { execAfterInsert = e.target.checked; });
        return cb;
      })(),
      '插入并立即执行（回车）'),
  );

  const m = modal({
    title: `发送命令：${c.name}`,
    body,
    footer: [
      el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
      el('button', {
        class: 'btn btn-primary',
        onclick: () => {
          // 校验占位符（F5.2：全部必填）
          const missing = [...inputs.entries()].filter(([, inp]) => !inp.value).map(([n]) => `{{${n}}}`);
          if (missing.length) return toast(`请填写 ${missing.join(' ')}`, 'warn');
          let text = c.content.replace(/\{\{\s*([A-Za-z0-9_.\-\u4e00-\u9fa5]+)\s*\}\}/g, (m, name) =>
            inputs.has(name) ? inputs.get(name).value : m);
          if (/\{\{.*?\}\}/.test(text)) return toast('存在未识别的占位符，请检查命令内容', 'warn');
          m.close();
          post(`/api/commands/${c.id}/use`).catch(() => {});
          sendText(tab, text + (execAfterInsert ? '\n' : ''));
        },
      }, '发送'),
    ],
  });
  const first = inputs.values().next().value;
  if (first) first.focus();
}

function sendText(tab, text) {
  if (!tab.ws || tab.ws.readyState !== 1) return toast('连接已断开', 'warn');
  tab.ws.send(new TextEncoder().encode(text));
}

// ---------- 终端主区 ----------
function buildMain() {
  const main = el('div', { class: 'term-main' });
  main.append(
    el('div', { class: 'term-tabs', id: 'term-tabs' }),
    el('div', { class: 'term-area', id: 'term-area' },
      el('div', { class: 'term-empty' }, '← 在左侧选择一台主机开始连接')),
  );
  return main;
}

function openTerminal(host) {
  for (const [k, t] of tabs) {
    if (t.hostId === host.id) { activateTab(k); return; }
  }
  const key = `h${host.id}-${Date.now()}`;
  const pane = el('div', { class: 'term-pane', style: { display: 'none' } });
  const area = document.getElementById('term-area');
  area.replaceChildren(pane);

  const term = new window.Terminal({
    cursorBlink: true,
    fontSize: 14,
    fontFamily: '"Cascadia Code", Consolas, "JetBrains Mono", Menlo, monospace',
    theme: { background: '#0b0f14' },
    scrollback: 5000,
    convertEol: false,
  });
  const fit = new window.FitAddon.FitAddon();
  term.loadAddon(fit);
  term.loadAddon(new window.WebLinksAddon.WebLinksAddon());
  term.open(pane);
  try { fit.fit(); } catch { /* */ }

  const tab = { key, hostId: host.id, name: host.name, term, fit, pane, ws: null, pingTimer: null, ro: null, closed: false };
  tabs.set(key, tab);
  renderTabBar(key);
  activateTab(key);

  // 自适应尺寸 + resize 帧（F3.3）
  let resizeTimer = null;
  tab.ro = new ResizeObserver(() => {
    if (tab.pane.style.display === 'none' || tab.closed) return;
    try { fit.fit(); } catch { return; }
    if (resizeTimer) clearTimeout(resizeTimer);
    resizeTimer = setTimeout(() => {
      if (tab.ws && tab.ws.readyState === 1 && term.cols && term.rows) {
        tab.ws.send(JSON.stringify({ type: 'resize', cols: term.cols, rows: term.rows }));
      }
    }, 200);
  });
  tab.ro.observe(pane);

  term.onData(d => {
    if (tab.ws && tab.ws.readyState === 1) tab.ws.send(new TextEncoder().encode(d));
  });

  connectWs(tab, host);
}

function connectWs(tab, host) {
  showOverlay(tab, '连接中…', null);
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const cols = tab.term.cols || 100, rows = tab.term.rows || 30;
  const ws = new WebSocket(`${proto}//${location.host}/ws/terminal?hostId=${host.id}&cols=${cols}&rows=${rows}`);
  tab.ws = ws;
  tab.closed = false;
  ws.binaryType = 'arraybuffer';

  ws.onmessage = ev => {
    if (typeof ev.data === 'string') {
      let msg;
      try { msg = JSON.parse(ev.data); } catch { return; }
      if (msg.type === 'connected') {
        hideOverlay(tab);
        tab.term.focus();
        tab.term.writeln(`\x1b[90m── 已连接 ${host.sshUsername}@${host.hostname}:${host.port} · 指纹 ${msg.fingerprint || '?'} · ${msg.recording ? '会话录制中' : '本主机未开启录制'} ──\x1b[0m`);
      } else if (msg.type === 'error') {
        const text = ERROR_TEXT[msg.code] || msg.message || msg.code;
        showOverlay(tab, `连接失败：${text}`, true);
      } else if (msg.type === 'closed') {
        tab.closed = true;
        const reasonText = {
          IDLE_TIMEOUT: '空闲超时，会话已自动断开',
          HEARTBEAT_TIMEOUT: '心跳超时，连接已断开',
          SERVER_SHUTDOWN: '服务已重启，连接断开',
          SSH_CLOSED: '远端 shell 已退出',
          SSH_ERROR: 'SSH 通道错误',
        }[msg.reason] || msg.reason || '连接已关闭';
        showOverlay(tab, reasonText, true);
      }
      return;
    }
    tab.term.write(new Uint8Array(ev.data));
  };

  ws.onclose = () => {
    if (!tab.closed) {
      tab.closed = true;
      showOverlay(tab, '连接已断开', true);
    }
    if (tab.pingTimer) { clearInterval(tab.pingTimer); tab.pingTimer = null; }
  };
  ws.onerror = () => { /* onclose 会跟随 */ };

  tab.pingTimer = setInterval(() => {
    if (ws.readyState === 1) ws.send(JSON.stringify({ type: 'ping' }));
  }, 30000);
}

function showOverlay(tab, text, reconnectable) {
  hideOverlay(tab);
  const overlay = el('div', { class: 'overlay' },
    el('div', { class: 'msg' }, text),
    reconnectable ? el('button', {
      class: 'btn btn-primary',
      onclick: () => {
        const hosts = JSON.parse(root.dataset.hosts || '[]');
        const host = hosts.find(h => h.id === tab.hostId);
        if (host) { tab.term.reset(); connectWs(tab, host); }
      },
    }, '重新连接') : null,
  );
  tab.overlay = overlay;
  tab.pane.append(overlay);
}

function hideOverlay(tab) {
  if (tab.overlay) { tab.overlay.remove(); tab.overlay = null; }
}

function renderTabBar(active) {
  const bar = document.getElementById('term-tabs');
  if (!bar) return;
  bar.replaceChildren();
  for (const [key, t] of tabs) {
    const tabEl = el('div', {
      class: `term-tab${key === active ? ' active' : ''}`,
      onclick: e => {
        if (e.target.classList.contains('close')) return;
        activateTab(key);
      },
    },
      el('span', {}, t.name),
      el('span', {
        class: 'close',
        onclick: () => closeTab(t, false),
      }, '×'),
    );
    bar.append(tabEl);
  }
}

function activateTab(key) {
  activeKey = key;
  for (const [k, t] of tabs) {
    t.pane.style.display = k === key ? '' : 'none';
  }
  const area = document.getElementById('term-area');
  const tab = tabs.get(key);
  if (tab) {
    if (!tab.pane.isConnected) area.replaceChildren(tab.pane);
    try { tab.fit.fit(); } catch { /* */ }
    tab.term.focus();
  }
  renderTabBar(key);
}

function closeTab(tab, silent) {
  if (tab.pingTimer) clearInterval(tab.pingTimer);
  if (tab.ro) tab.ro.disconnect();
  if (tab.ws) { try { tab.ws.close(); } catch { /* */ } }
  tab.term.dispose();
  tab.pane.remove();
  tabs.delete(tab.key);
  if (activeKey === tab.key) {
    const next = tabs.keys().next();
    if (!next.done) activateTab(next.value);
    else {
      activeKey = null;
      document.getElementById('term-area').replaceChildren(
        el('div', { class: 'term-empty' }, '← 在左侧选择一台主机开始连接'));
      renderTabBar(null);
    }
  } else {
    renderTabBar(activeKey);
  }
}
