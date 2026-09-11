// 文件管理视图（F7）：SFTP 目录浏览/上传/下载/重命名/删除/改权限
// v0.3.4：独立 HTTP 接口（F7.2），单文件上限 500MB；上传/下载/删除等均入审计
import { get, post, upload } from '../api.js';
import { el, toast, modal, confirmDialog, fmtTime } from '../ui.js';

const UPLOAD_LIMIT_MB = 500; // 与 webshell.sftp.upload-limit-mb 保持一致

export function render(root, api) {
  let hosts = [];
  let hostId = null;
  let cwd = null; // 当前目录（服务端返回的规范绝对路径）

  const hostSelect = el('select', { class: 'inp', style: { width: 220 } });
  const crumbs = el('div', { class: 'hint', style: { padding: '2px 0 10px', wordBreak: 'break-all' } });
  const tableWrap = el('div', { class: 'tbl-wrap' });
  const fileInput = el('input', { type: 'file', style: { display: 'none' } });
  const uploadBtn = el('button', { class: 'btn btn-primary', onclick: () => fileInput.click() }, '上传');

  fileInput.addEventListener('change', async () => {
    const file = fileInput.files[0];
    fileInput.value = '';
    if (!file || !hostId || !cwd) return;
    if (file.size > UPLOAD_LIMIT_MB * 1024 * 1024) {
      return toast(`文件超过单文件上限 ${UPLOAD_LIMIT_MB}MB`, 'err');
    }
    uploadBtn.disabled = true;
    uploadBtn.textContent = '上传中…';
    const t0 = performance.now();
    try {
      const fd = new FormData();
      fd.append('dir', cwd);
      fd.append('file', file);
      const r = await upload(`/api/hosts/${hostId}/sftp/upload`, fd);
      toast(`已上传 ${file.name}（${fmtSize(r.bytes)}，用时 ${((performance.now() - t0) / 1000).toFixed(1)}s）`, 'ok');
      loadList(cwd);
    } catch (e) {
      toast(`上传失败：${e.message}`, 'err', 6000);
    } finally {
      uploadBtn.disabled = false;
      uploadBtn.textContent = '上传';
    }
  });

  const panel = el('div', { class: 'panel', style: { margin: 0, height: '100%', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head' },
      el('h2', {}, '文件管理'),
      hostSelect,
      el('div', { class: 'spacer' }),
      el('button', { class: 'btn btn-sm', onclick: () => (cwd ? loadList(cwd) : null) }, '刷新'),
      uploadBtn,
    ),
    el('div', { class: 'panel-body', style: { display: 'flex', flexDirection: 'column', overflow: 'auto' } },
      crumbs,
      tableWrap,
    ),
    fileInput,
  );
  root.append(el('div', { class: 'page' }, panel));

  hostSelect.addEventListener('change', () => {
    hostId = parseInt(hostSelect.value) || null;
    cwd = null;
    if (hostId) loadList(null);
    else tableWrap.replaceChildren(el('span', { class: 'hint' }, '请选择主机'));
  });

  function fmtSize(n) {
    if (n == null) return '-';
    if (n < 1024) return `${n} B`;
    if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
    if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + ' MB';
    return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB';
  }

  function renderCrumbs() {
    const parts = [];
    if (cwd === null) { crumbs.replaceChildren(el('span', {}, '—')); return; }
    const segs = cwd.split('/').filter(Boolean);
    crumbs.replaceChildren(
      el('a', { style: { cursor: 'pointer' }, onclick: () => loadList('/') }, '/'),
      ...segs.flatMap((s, i) => [
        el('span', {}, ' '),
        el('a', { style: { cursor: 'pointer' }, onclick: () => loadList('/' + segs.slice(0, i + 1).join('/')) }, s),
      ]),
    );
  }

  // v0.6.1：fetch+blob 下载（复用 hosts.js 导出模式）——原先裸 <a>.click() 导航在
  // 401/403/404 时会把整页带离 SPA（浏览器直接打开 JSON 错误响应）
  async function download(e) {
    const path = cwd === '/' ? '/' + e.name : cwd + '/' + e.name;
    const url = `/api/hosts/${hostId}/sftp/download?path=${encodeURIComponent(path)}`;
    toast(`正在下载 ${e.name}…`, 'info', 1500);
    try {
      const res = await fetch(url);
      if (!res.ok) {
        if (res.status === 401) window.dispatchEvent(new CustomEvent('app:unauthorized'));
        let data = {}; try { data = await res.json(); } catch { /* 空响应 */ }
        throw new Error((data && data.message) || `HTTP ${res.status}`);
      }
      const blob = await res.blob();
      const a = el('a', { href: URL.createObjectURL(blob), download: e.name });
      document.body.append(a); a.click(); a.remove(); URL.revokeObjectURL(a.href);
      toast(`已下载 ${e.name}`, 'ok');
    } catch (err) {
      toast(`下载失败：${err.message}`, 'err', 6000);
    }
  }

  function openRename(e) {
    const input = el('input', { class: 'inp', value: e.name });
    const m = modal({
      title: `重命名（${cwd}）`,
      body: el('label', { class: 'fld' }, '新名称', input),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        el('button', {
          class: 'btn btn-primary',
          onclick: async e2 => {
            // v0.6.11：请求期间禁用，双击防重
            const btn = e2.currentTarget;
            if (btn.disabled) return;
            btn.disabled = true;
            try {
              await post(`/api/hosts/${hostId}/sftp/rename`, { path: cwd + '/' + e.name, newName: input.value.trim() });
              m.close();
              toast('已重命名', 'ok');
              loadList(cwd);
            } catch (err) { toast(err.message, 'err'); }
            finally { btn.disabled = false; }
          },
        }, '确定'),
      ],
    });
    input.focus();
    input.select();
  }

  function openChmod(e) {
    const input = el('input', { class: 'inp', value: e.mode, placeholder: '如 644 / 755', maxlength: 4, style: { width: 120 } });
    const m = modal({
      title: `修改权限（${e.name}）`,
      body: el('label', { class: 'fld' }, '八进制权限', input),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        el('button', {
          class: 'btn btn-primary',
          onclick: async e2 => {
            // v0.6.11：请求期间禁用，双击防重
            const btn = e2.currentTarget;
            if (btn.disabled) return;
            btn.disabled = true;
            try {
              await post(`/api/hosts/${hostId}/sftp/chmod`, { path: cwd + '/' + e.name, mode: input.value.trim() });
              m.close();
              toast('权限已修改', 'ok');
              loadList(cwd);
            } catch (err) { toast(err.message, 'err'); }
            finally { btn.disabled = false; }
          },
        }, '确定'),
      ],
    });
    input.focus();
    input.select();
  }

  async function removeEntry(e) {
    const ok = await confirmDialog('删除', `确定删除「${e.name}」${e.isDir ? '（目录须为空）' : ''}？`, true);
    if (!ok) return;
    try {
      await post(`/api/hosts/${hostId}/sftp/delete`, { path: cwd + '/' + e.name });
      toast('已删除', 'ok');
      loadList(cwd);
    } catch (err) { toast(err.message, 'err'); }
  }

  function renderList(r) {
    cwd = r.path;
    renderCrumbs();
    tableWrap.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {}, ['名称', '大小', '修改时间', '权限', '操作'].map(t => el('th', {}, t)))),
      el('tbody', {},
        r.entries.map(e => el('tr', {},
          el('td', {},
            e.isDir
              ? el('a', { style: { cursor: 'pointer', fontWeight: 600 }, onclick: () => loadList(cwd + '/' + e.name) }, '📁 ' + e.name)
              : el('span', { class: 'mono' }, e.name)),
          el('td', { class: 'hint' }, e.isDir ? '-' : fmtSize(e.size)),
          el('td', { class: 'hint' }, e.mtimeMs ? fmtTime(new Date(e.mtimeMs).toISOString()) : '-'),
          el('td', { class: 'mono hint' }, e.mode),
          el('td', {},
            !e.isDir ? el('button', { class: 'btn btn-sm', onclick: () => download(e) }, '下载') : null,
            el('button', { class: 'btn btn-sm', style: { marginLeft: 6 }, onclick: () => openRename(e) }, '重命名'),
            el('button', { class: 'btn btn-sm', style: { marginLeft: 6 }, onclick: () => openChmod(e) }, '权限'),
            el('button', { class: 'btn btn-sm btn-danger', style: { marginLeft: 6 }, onclick: () => removeEntry(e) }, '删除'),
          ),
        )),
        r.truncated ? el('tr', {}, el('td', { colspan: 5, class: 'hint' }, `条目过多，仅显示前 ${r.entries.length} 项`)) : null,
      ),
    ));
  }

  // v0.6.5：请求时序守卫——快速连续点击目录时旧响应可能后到，原先会覆盖新列表
  // 并把 cwd 改回旧目录（渲染与面包屑都错位），过期响应直接丢弃
  let listSeq = 0;
  async function loadList(path) {
    if (!hostId) return;
    const seq = ++listSeq;
    try {
      const q = path ? `?path=${encodeURIComponent(path)}` : '';
      const r = await get(`/api/hosts/${hostId}/sftp/list${q}`);
      if (seq !== listSeq) return;
      renderList(r);
    } catch (e) {
      if (seq !== listSeq) return;
      tableWrap.replaceChildren(el('span', { class: 'hint' }, e.message));
      toast(e.message, 'err');
    }
  }

  get('/api/hosts').then(list => {
    hosts = list;
    hostSelect.replaceChildren(
      el('option', { value: '' }, '选择主机…'),
      ...list.map(h => el('option', { value: h.id }, `${h.name}（${h.sshUsername}@${h.hostname}）`)),
    );
    if (!list.length) tableWrap.replaceChildren(el('span', { class: 'hint' }, '暂无可见主机，请先到「主机」页添加'));
  }).catch(e => toast(e.message, 'err'));

  return {};
}

export function destroy() {
  // 本视图不持有 WebSocket/定时器，无需清理
}
