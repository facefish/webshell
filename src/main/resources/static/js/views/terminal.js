// 终端视图：主机卡片 + 多标签 xterm + WS 透传 + 命令快捷面板（F3/F5.3）
// v0.3：会话暂留与恢复（F9）、搜索（F14.1）、OSC 52 剪贴板（F14.2）、连接信息条（F14.3）
import { get, post } from '../api.js';
import { el, toast, modal, fmtTime, debounce, stripAnsi } from '../ui.js';

const tabs = new Map(); // key -> {hostId, name, term, fit, ws, pane, overlay, pingTimer, ro, closed, ...}
let activeKey = null;
let root = null;
let cmdList = [];
let cmdSearch = '';
let execAfterInsert = false; // "插入并执行"开关（会话内记忆，F5.3）
let hostCache = []; // 已解析的主机列表，避免搜索框每次键入重新 JSON.parse
let resumeBusy = false; // 恢复询问弹窗挂起中（v0.6.5：防连点堆叠多个弹窗/多开连接）
const openingHosts = new Set(); // v0.6.7：openTerminal 进行中的主机（await 暂留查询期间防双击双开标签）
// 按键热路径复用同一个编码器，不为每次输入分配新 TextEncoder
const ENCODER = new TextEncoder();

const ERROR_TEXT = {
  AUTH_FAILED: '认证失败：SSH 用户名或密码/私钥不正确',
  HOSTKEY_CHANGED: '主机公钥指纹变更，连接已拒绝（可能的中间人攻击）',
  TARGET_NOT_ALLOWED: '目标地址被安全策略拒绝',
  HOST_UNREACHABLE: '无法连接目标主机（网络不通/端口未开放/超时）',
  KEY_INVALID: '私钥无法解析或 passphrase 错误',
  HOST_NOT_FOUND: '主机不存在',
  FORBIDDEN: '无权访问该主机',
  SESSION_NOT_RESUMABLE: '暂留会话已过期或不可恢复',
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
  // 切换视图/离开页面：不发送 exit，服务端将暂留会话（F9）
  for (const [, t] of tabs) closeTab(t, true);
  tabs.clear();
  activeKey = null;
  hostCache = [];
}

// ---------- 侧栏 ----------
function buildSidebar() {
  const sidebar = el('div', { class: 'term-sidebar' });
  // v0.6.5：搜索防抖——每键全量重建主机/命令列表在数据多时明显卡顿（keyword 即时更新，渲染合并）
  const hostSearch = el('input', {
    class: 'inp', placeholder: '搜索主机…', style: { margin: '0 10px 6px', width: 'calc(100% - 20px)' },
  });
  hostSearch.addEventListener('input', debounce(
    () => renderHostList(hostSearch.value.trim().toLowerCase()), 250));
  const cmdSearchInput = el('input', {
    class: 'inp', placeholder: '搜索命令…', style: { margin: '0 10px 6px', width: 'calc(100% - 20px)' },
  });
  const renderCmdListDebounced = debounce(() => renderCmdList(), 250);
  cmdSearchInput.addEventListener('input', () => {
    cmdSearch = cmdSearchInput.value.trim().toLowerCase();
    renderCmdListDebounced();
  });
  sidebar.append(
    el('div', { class: 'section' },
      el('div', { class: 'sec-title' }, '主机',
        el('span', { class: 'hint' }, '点击连接')),
      hostSearch,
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
      cmdSearchInput,
      el('div', { class: 'cmd-list', id: 'cmd-list' }),
    ),
  );
  return sidebar;
}

async function loadHosts() {
  try {
    hostCache = await get('/api/hosts');
    renderHostList('');
  } catch (e) { toast(e.message, 'err'); }
}

function renderHostList(filter) {
  const box = document.getElementById('host-list');
  if (!box) return;
  const hosts = hostCache;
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
    !cmdSearch || `${c.name} ${c.content} ${c.tags || ''}`.toLowerCase().includes(cmdSearch));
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
  wsSendText(tab.ws, text);
}

// 分块发送（v0.5.2）：大段粘贴若一次性发送会超过服务端 WS 帧上限（1009 断连），
// 按 4KB 码元切块；边界若落在代理对前半则让出一码元，避免产生非法 UTF-8
function wsSendText(ws, text) {
  const CHUNK = 4096;
  let i = 0;
  while (i < text.length) {
    let end = Math.min(i + CHUNK, text.length);
    if (end < text.length) {
      const c = text.charCodeAt(end - 1);
      if (c >= 0xD800 && c <= 0xDBFF) end--;
    }
    ws.send(ENCODER.encode(text.slice(i, end)));
    i = end;
  }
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

async function openTerminal(host) {
  for (const [k, t] of tabs) {
    if (t.hostId === host.id) { activateTab(k); return; }
  }
  if (resumeBusy) return; // 已有恢复询问弹窗挂起：忽略重复点击（v0.6.5）
  // v0.6.7：await 暂留查询期间 tabs 里还没有该主机，快速双击原先会开出两个标签/两条 SSH
  // 连接；进行中登记，finally 移除
  if (openingHosts.has(host.id)) return;
  openingHosts.add(host.id);
  try {
    // F9.3：有可恢复的暂留会话时先询问（多个时取最新的——旧的可去设置页逐个终止）
    let resumeId = null;
    try {
      const data = await get('/api/sessions/parked');
      const mine = (data.items || []).filter(s => s.hostId === host.id);
      if (mine.length) {
        const latest = [...mine].sort((a, b) =>
          String(b.startedAt || '').localeCompare(String(a.startedAt || '')))[0];
        resumeBusy = true;
        try { resumeId = await askResume(latest, host, mine.length); } finally { resumeBusy = false; }
      }
    } catch { /* 查询失败按新会话处理 */ }
    if (resumeId === undefined) return; // modal 异常关闭（遮罩/×/ESC）= 取消，不新建连接
    createTab(host, resumeId);
  } finally {
    openingHosts.delete(host.id);
  }
}

function askResume(parked, host, total) {
  // 返回值约定：parked.id=恢复；null=新建会话；undefined=取消（v0.6.5 修复：
  // 原先 onClose 也 resolve null，导致"取消"被当成"新建"，直接开出一条新 SSH 连接）
  return new Promise(resolve => {
    let decided = false; // m.close() 会触发 onClose，避免覆盖按钮的选择
    const decide = v => { if (!decided) { decided = true; resolve(v); } };
    const m = modal({
      title: '发现可恢复的会话',
      body: el('div', {},
        el('p', { style: { margin: '0 0 6px' } },
          `主机「${host.name}」有 ${total > 1 ? `${total} 个暂留会话，以下为最近一个（其余可在设置页终止）` : '一个暂留中的会话'}（开始于 ${fmtTime(parked.startedAt)}）。`),
        el('p', { class: 'hint', style: { margin: 0 } },
          '恢复可继续远端现场；恢复后的完整输出（含断开期间）可在审计页回放。')),
      footer: [
        el('button', { class: 'btn', onclick: () => { decide(null); m.close(); } }, '新建会话'),
        el('button', { class: 'btn btn-primary', onclick: () => { decide(parked.id); m.close(); } }, '恢复会话'),
      ],
      onClose: () => decide(undefined),
    });
  });
}

function createTab(host, resumeId) {
  // v0.6.8：await 暂留询问期间视图可能已被切换/销毁（弹窗挂在不随视图清理的 #modal-root），
  // 此时 term-area 已不在文档中——原先直接 NPE 式抛错，连接静默失败
  const area = document.getElementById('term-area');
  if (!area) return;
  const key = `h${host.id}-${Date.now()}`;
  const pane = el('div', { class: 'term-pane', style: { display: 'none' } });
  const toolbar = buildToolbar();
  const infobar = el('div', { class: 'term-info hidden' });
  const termHost = el('div', { class: 'term-host' });
  pane.append(toolbar, infobar, termHost);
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
  const search = new window.SearchAddon.SearchAddon();
  term.loadAddon(search);
  term.open(termHost);
  try { fit.fit(); } catch { /* */ }

  const tab = {
    key, hostId: host.id, name: host.name, host, term, fit, search, pane, toolbar, infobar,
    ws: null, pingTimer: null, ro: null, closed: false,
    sessionId: null, recording: false, connectedAt: 0, infoTimer: null,
  };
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
  tab.ro.observe(termHost);

  term.onData(d => {
    if (tab.ws && tab.ws.readyState === 1) wsSendText(tab.ws, d);
  });

  // F14.1：Ctrl+F 唤起搜索
  term.attachCustomKeyEventHandler(e => {
    if ((e.ctrlKey || e.metaKey) && !e.altKey && e.type === 'keydown'
        && e.key.toLowerCase() === 'f') {
      toggleSearch(tab, true);
      return false;
    }
    return true;
  });

  // F14.2：OSC 52（默认关闭，设置页开启；确认后写剪贴板，只写不读）
  if (term.parser && term.parser.registerOscHandler) {
    term.parser.registerOscHandler(52, data => {
      if (localStorage.getItem('webshell-osc52') !== '1') return true;
      const i = data.indexOf(';');
      const b64 = i >= 0 ? data.slice(i + 1) : data;
      if (!b64 || b64 === '?') return true; // 剪贴板读取请求一律忽略
      try {
        const text = new TextDecoder().decode(Uint8Array.from(atob(b64), ch => ch.charCodeAt(0)));
        offerCopy(text);
      } catch { /* 非法 base64 */ }
      return true;
    });
  }

  connectWs(tab, host, resumeId);
}

// ---------- F14.1 搜索工具条 ----------
function buildToolbar() {
  const input = el('input', {
    class: 'inp inp-sm', placeholder: '搜索终端内容…',
    style: { width: '200px', display: 'none' },
    oninput: () => doSearch(false),
    onkeydown: e => {
      if (e.key === 'Enter') { e.preventDefault(); doSearch(e.shiftKey); }
      if (e.key === 'Escape') { e.preventDefault(); toggleSearch(activeTab(), false); }
    },
  });
  const bar = el('div', { class: 'term-toolbar', style: { display: 'none' } },
    input,
    el('button', { class: 'btn btn-sm', title: '上一个（Shift+Enter）', onclick: () => doSearch(true) }, '↑'),
    el('button', { class: 'btn btn-sm', title: '下一个（Enter）', onclick: () => doSearch(false) }, '↓'),
    el('button', {
      class: 'btn btn-sm', title: '关闭（Esc）',
      onclick: () => toggleSearch(activeTab(), false),
    }, '×'),
  );
  bar._input = input;
  return bar;
}

function activeTab() { return activeKey ? tabs.get(activeKey) : null; }

function toggleSearch(tab, show) {
  if (!tab) return;
  tab.toolbar.style.display = show ? '' : 'none';
  if (show) {
    tab.toolbar._input.focus();
  } else {
    try { tab.search.clearDecorations(); } catch { /* */ }
    tab.term.focus();
  }
}

function doSearch(previous) {
  const tab = activeTab();
  if (!tab) return;
  const q = tab.toolbar._input.value;
  try {
    if (!q) { tab.search.clearDecorations(); return; }
    if (previous) tab.search.findPrevious(q);
    else tab.search.findNext(q);
  } catch { /* addon 未就绪 */ }
}

// ---------- F14.2 OSC 52：确认后写剪贴板 ----------
function offerCopy(text) {
  const offer = el('div', { class: 'clip-offer' },
    el('span', {}, `远端请求复制 ${text.length} 个字符到剪贴板`),
    el('button', {
      class: 'btn btn-sm btn-primary',
      onclick: async () => {
        try {
          await navigator.clipboard.writeText(text);
          toast('已复制到剪贴板', 'ok');
        } catch { toast('浏览器拒绝了剪贴板访问', 'err'); }
        offer.remove();
      },
    }, '允许复制'),
    el('button', { class: 'btn btn-sm', onclick: () => offer.remove() }, '忽略'),
  );
  document.getElementById('toast-root').append(offer);
  setTimeout(() => offer.remove(), 15000);
}

// ---------- 连接（F9：支持恢复暂留会话） ----------
function connectWs(tab, host, resumeId) {
  showOverlay(tab, resumeId ? '恢复连接中…' : '连接中…', null);
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const cols = tab.term.cols || 100, rows = tab.term.rows || 30;
  let url = `${proto}//${location.host}/ws/terminal?hostId=${host.id}&cols=${cols}&rows=${rows}`;
  if (resumeId) url += `&resumeSessionId=${resumeId}`;
  const ws = new WebSocket(url);
  // v0.6.1：重连前清残留心跳（旧 socket 的 onclose 因守卫不再代清，防止定时器叠加）
  if (tab.pingTimer) { clearInterval(tab.pingTimer); tab.pingTimer = null; }
  tab.ws = ws;
  tab.closed = false;
  ws.binaryType = 'arraybuffer';

  ws.onmessage = ev => {
    if (ws !== tab.ws) return; // v0.6.1：旧连接的迟到事件一律忽略（重连后新连接接管）
    if (typeof ev.data === 'string') {
      let msg;
      try { msg = JSON.parse(ev.data); } catch { return; }
      if (msg.type === 'connected') {
        markConnected(tab, msg.sessionId, msg.recording);
        hideOverlay(tab);
        tab.term.focus();
        // v0.6.11：主机名/SSH用户名/指纹是宿主可控字段，写入终端前剥离转义与控制字符
        // （含恶意序列的"主机名"可清屏、伪造提示符或发 OSC 52 剪贴板请求）
        tab.term.writeln(`\x1b[90m── 已连接 ${stripAnsi(host.sshUsername)}@${stripAnsi(host.hostname)}:${host.port} · 指纹 ${stripAnsi(msg.fingerprint || '?')} · ${msg.recording ? '会话录制中' : '本主机未开启录制'} ──\x1b[0m`);
      } else if (msg.type === 'attached') {
        // F9.3：暂留会话已恢复（不做输出回填）
        markConnected(tab, msg.sessionId, msg.recording);
        hideOverlay(tab);
        tab.term.focus();
        tab.term.writeln(`\x1b[90m── 会话已恢复；断开期间的输出请在「审计」页回放查看 ──\x1b[0m`);
      } else if (msg.type === 'error') {
        const text = ERROR_TEXT[msg.code] || msg.message || msg.code;
        showOverlay(tab, `连接失败：${text}`, tab.sessionId ? 'resume' : true);
      } else if (msg.type === 'closed') {
        tab.closed = true;
        stopInfo(tab);
        const reasonText = {
          IDLE_TIMEOUT: '空闲超时，会话已自动断开',
          HEARTBEAT_TIMEOUT: '心跳超时，连接已断开',
          SERVER_SHUTDOWN: '服务已重启，连接断开',
          SSH_CLOSED: '远端 shell 已退出',
          SSH_ERROR: 'SSH 通道错误',
          PARK_EXPIRED: '暂留超时，会话已关闭',
          CLIENT_CLOSED: '会话已关闭',
        }[msg.reason] || msg.reason || '连接已关闭';
        showOverlay(tab, reasonText, true);
      }
      return;
    }
    tab.term.write(new Uint8Array(ev.data));
  };

  ws.onclose = () => {
    // v0.6.1：旧连接的 onclose 不得触碰新连接——否则会清掉新连接的心跳定时器、
    // 在已恢复的终端上盖出假"连接已断开"遮罩
    if (ws !== tab.ws) return;
    if (tab.pingTimer) { clearInterval(tab.pingTimer); tab.pingTimer = null; }
    if (!tab.closed) {
      // F9：异常断开（网络/刷新/切页）——服务端已暂留，可恢复
      tab.closed = true;
      stopInfo(tab);
      showOverlay(tab, '连接已断开。会话已在服务端暂留（默认 5 分钟内可恢复）', 'resume');
    }
  };
  ws.onerror = () => { /* onclose 会跟随 */ };

  tab.pingTimer = setInterval(() => {
    if (ws.readyState === 1) ws.send(JSON.stringify({ type: 'ping' }));
  }, 30000);
}

function markConnected(tab, sessionId, recording) {
  tab.sessionId = sessionId;
  tab.recording = !!recording;
  tab.connectedAt = Date.now();
  startInfo(tab);
}

// ---------- F14.3 信息条 ----------
function startInfo(tab) {
  stopInfo(tab);
  tab.infobar.classList.remove('hidden');
  const fmt = ms => {
    const s = Math.floor(ms / 1000);
    const p = n => String(n).padStart(2, '0');
    return `${Math.floor(s / 3600) ? Math.floor(s / 3600) + 'h' : ''}${p(Math.floor(s / 60) % 60)}m${p(s % 60)}s`;
  };
  const render = () => {
    const h = tab.host;
    tab.infobar.replaceChildren(
      el('span', { class: 'mono' }, `${h.sshUsername}@${h.hostname}:${h.port}`),
      el('span', {}, `已连接 ${fmt(Date.now() - tab.connectedAt)}`),
      el('span', { class: tab.recording ? 'rec-on' : '' },
        tab.recording ? '● 会话录制中' : '○ 未开启录制'),
    );
  };
  render();
  tab.infoTimer = setInterval(render, 1000);
}

function stopInfo(tab) {
  if (tab.infoTimer) { clearInterval(tab.infoTimer); tab.infoTimer = null; }
}

function showOverlay(tab, text, mode) {
  hideOverlay(tab);
  let action = null;
  if (mode === 'resume') {
    action = el('div', { style: { display: 'flex', gap: '8px' } },
      el('button', {
        class: 'btn btn-primary',
        onclick: () => connectWs(tab, tab.host, tab.sessionId),
      }, '恢复会话'),
      el('button', {
        class: 'btn',
        onclick: () => { tab.term.reset(); connectWs(tab, tab.host, null); },
      }, '新建会话'),
    );
  } else if (mode === true) {
    action = el('button', {
      class: 'btn btn-primary',
      onclick: () => {
        const host = hostCache.find(h => h.id === tab.hostId);
        if (host) { tab.term.reset(); connectWs(tab, host, null); }
      },
    }, '重新连接');
  }
  const overlay = el('div', { class: 'overlay' },
    el('div', { class: 'msg' }, text),
    action);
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
  // F9.4：用户点 × 显式关闭 → 通知服务端立即终止（不暂留）；silent = 视图销毁 → 断开即暂留
  if (!silent && tab.ws && tab.ws.readyState === 1) {
    try { tab.ws.send(JSON.stringify({ type: 'exit' })); } catch { /* */ }
  }
  if (tab.pingTimer) clearInterval(tab.pingTimer);
  stopInfo(tab);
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
