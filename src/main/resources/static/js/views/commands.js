// 命令库视图（F5）：CRUD + 共享命令（ADMIN）+ 占位符提示
// v0.6.3：搜索（名称/内容/标签）+ 标签过滤 + 排序（名称/使用次数/最近使用）+ 收藏置顶（localStorage）
import { get, post, put, del } from '../api.js';
import { el, toast, modal, confirmDialog, fmtTime, debounce } from '../ui.js';

const FAV_KEY = 'webshell-cmd-favs';

function loadFavs() {
  try { return new Set(JSON.parse(localStorage.getItem(FAV_KEY) || '[]')); }
  catch { return new Set(); }
}
function saveFavs(set) {
  localStorage.setItem(FAV_KEY, JSON.stringify([...set]));
}
function splitTags(tags) {
  return (tags || '').split(/[,，]/).map(s => s.trim()).filter(Boolean);
}

export function render(root, api) {
  const isAdmin = api.me.role === 'ADMIN';
  const tableWrap = el('div', { class: 'tbl-wrap' });

  // ---------- 过滤/排序/收藏状态（全部客户端处理：数据已全量在手，即时响应） ----------
  let all = [];
  let keyword = '';
  let tagFilter = '';
  let sortBy = 'default';
  const favs = loadFavs();

  const searchInput = el('input', {
    class: 'inp', placeholder: '搜索名称 / 内容 / 标签…', style: { width: 220 },
  });
  // v0.6.5：keyword 即时更新、渲染防抖——原先每键全量重建表格，命令多时输入卡顿
  const renderTableDebounced = debounce(renderTable, 250);
  searchInput.addEventListener('input', () => {
    keyword = searchInput.value.trim().toLowerCase();
    renderTableDebounced();
  });
  const tagSelect = el('select', {
    class: 'inp', style: { width: 140 },
    onchange: e => { tagFilter = e.target.value; renderTable(); },
  }, el('option', { value: '' }, '全部标签'));
  const sortSelect = el('select', {
    class: 'inp', style: { width: 130 },
    onchange: e => { sortBy = e.target.value; renderTable(); },
  },
    el('option', { value: 'default' }, '默认排序'),
    el('option', { value: 'name' }, '按名称'),
    el('option', { value: 'useCount' }, '按使用次数'),
    el('option', { value: 'lastUsedAt' }, '按最近使用'));
  const countHint = el('span', { class: 'hint' }, '');

  const panel = el('div', { class: 'panel', style: { margin: 0, height: '100%', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head' },
      el('h2', {}, '命令库'),
      el('span', { class: 'hint' }, '支持 {{变量}} 占位符，发送时弹窗填写'),
      el('div', { class: 'spacer' }),
      el('button', { class: 'btn btn-primary', onclick: () => openForm(null) }, '+ 新增命令'),
    ),
    el('div', { class: 'panel-head', style: { paddingTop: 0 } },
      searchInput, tagSelect, sortSelect, countHint),
    tableWrap,
  );
  root.append(el('div', { class: 'page' }, panel));

  function visibleList() {
    let list = all;
    if (keyword) {
      list = list.filter(c =>
        `${c.name}\n${c.content}\n${c.tags || ''}`.toLowerCase().includes(keyword));
    }
    if (tagFilter) {
      list = list.filter(c => splitTags(c.tags).includes(tagFilter));
    }
    switch (sortBy) {
      case 'name': list = [...list].sort((a, b) => a.name.localeCompare(b.name, 'zh-Hans-CN')); break;
      case 'useCount': list = [...list].sort((a, b) => b.useCount - a.useCount); break;
      case 'lastUsedAt':
        list = [...list].sort((a, b) => (b.lastUsedAt || '').localeCompare(a.lastUsedAt || ''));
        break;
    }
    // 收藏置顶：收藏组在前，组内保持当前排序
    return [...list.filter(c => favs.has(c.id)), ...list.filter(c => !favs.has(c.id))];
  }

  function renderTagOptions() {
    const tags = [...new Set(all.flatMap(c => splitTags(c.tags)))].sort((a, b) => a.localeCompare(b, 'zh-Hans-CN'));
    const cur = tagSelect.value;
    tagSelect.replaceChildren(el('option', { value: '' }, '全部标签'),
      ...tags.map(t => el('option', { value: t }, t)));
    tagSelect.value = tags.includes(cur) ? cur : '';
    if (tagSelect.value !== cur) { tagFilter = tagSelect.value; }
  }

  function toggleFav(id) {
    if (favs.has(id)) favs.delete(id); else favs.add(id);
    saveFavs(favs);
    renderTable();
  }

  function renderTable() {
    const list = visibleList();
    countHint.textContent = all.length ? `${list.length} / ${all.length} 条` : '';
    tableWrap.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {},
        ['★', '名称', '内容', '范围', '标签', '使用次数', '最近使用', '操作'].map(t => el('th', {}, t)))),
      el('tbody', {},
        list.map(c => el('tr', {},
          el('td', {},
            el('button', {
              class: 'btn btn-sm', title: favs.has(c.id) ? '取消收藏' : '收藏置顶',
              style: { padding: '2px 8px', color: favs.has(c.id) ? '#f0b429' : '', borderColor: favs.has(c.id) ? '#f0b429' : '' },
              onclick: () => toggleFav(c.id),
            }, favs.has(c.id) ? '★' : '☆')),
          el('td', {}, el('b', {}, c.name), c.remark ? el('div', { class: 'hint' }, c.remark) : null),
          el('td', { class: 'mono', style: { maxWidth: 380, whiteSpace: 'pre-wrap', fontSize: 12 } }, c.content),
          el('td', {}, el('span', { class: `badge ${c.shared ? 'blue' : 'gray'}` }, c.shared ? '共享' : '个人')),
          el('td', {}, c.tags ? splitTags(c.tags).map(t =>
            el('span', { class: 'badge gray', style: { marginRight: 4, cursor: 'pointer' }, onclick: () => { tagSelect.value = t; tagFilter = t; renderTable(); } }, t)) : '-'),
          el('td', {}, c.useCount),
          el('td', { class: 'hint' }, c.lastUsedAt ? fmtTime(c.lastUsedAt) : '-'),
          el('td', {},
            el('button', { class: 'btn btn-sm', onclick: () => openForm(c) }, '编辑'),
            el('button', { class: 'btn btn-sm btn-danger', style: { marginLeft: 6 }, onclick: async () => {
              if (await confirmDialog('删除命令', `确定删除「${c.name}」？`, true)) {
                try { await del(`/api/commands/${c.id}`); toast('已删除', 'ok'); reload(); } catch (e) { toast(e.message, 'err'); }
              }
            } }, '删除'),
          ),
        ))),
    ));
    if (!list.length) {
      tableWrap.append(el('div', { class: 'hint', style: { padding: 16 } },
        all.length ? '无匹配命令，试试调整搜索或标签过滤' : '暂无命令，点击右上角新增'));
    }
  }

  async function reload() {
    all = await get('/api/commands');
    renderTagOptions();
    renderTable();
  }

  function openForm(c) {
    const isEdit = !!c;
    const f = {
      name: el('input', { class: 'inp', value: c?.name || '' }),
      content: el('textarea', { class: 'inp', rows: 5, placeholder: 'systemctl restart {{service}}' }),
      tags: el('input', { class: 'inp', value: c?.tags || '', placeholder: '逗号分隔' }),
      remark: el('input', { class: 'inp', value: c?.remark || '' }),
    };
    if (c) f.content.value = c.content;
    // v0.6.8：非 ADMIN 新建时显示未勾选（提交恒为 false）——原先渲染为已勾选+禁用，
    // 用户保存后发现是个人命令，显示与实际相反
    const sharedCb = el('input', { type: 'checkbox', checked: c?.shared ? '' : null, disabled: !isAdmin ? '' : null });
    const preview = el('div', { class: 'hint' });
    const updatePreview = () => {
      const ph = (f.content.value.match(/\{\{\s*([A-Za-z0-9_.\-\u4e00-\u9fa5]+)\s*\}\}/g) || [])
        .map(s => s.replace(/\s/g, ''));
      preview.textContent = ph.length ? `占位符：${[...new Set(ph)].join(' ')}` : '无占位符';
    };
    f.content.addEventListener('input', updatePreview);

    const m = modal({
      title: isEdit ? `编辑命令：${c.name}` : '新增命令',
      body: el('div', {},
        el('div', { class: 'form-row' },
          el('label', { class: 'fld' }, '名称', f.name),
          el('label', { class: 'fld' }, '标签', f.tags)),
        el('label', { class: 'fld' }, '命令内容（支持多行与 {{变量}}）', f.content, preview),
        el('label', { class: 'fld' }, '备注', f.remark),
        el('label', { style: { display: 'flex', gap: 8, alignItems: 'center', cursor: isAdmin ? 'pointer' : 'not-allowed' } },
          sharedCb, '共享给全员（仅管理员可操作）')),
      footer: [
        el('button', { class: 'btn', onclick: () => m.close() }, '取消'),
        el('button', {
          class: 'btn btn-primary',
          onclick: async e => {
            // v0.6.11：请求期间禁用——双击会创建重复命令
            const btn = e.currentTarget;
            if (btn.disabled) return;
            btn.disabled = true;
            try {
              const body = {
                name: f.name.value.trim(),
                content: f.content.value,
                tags: f.tags.value.trim(),
                remark: f.remark.value.trim(),
                shared: isAdmin ? sharedCb.checked : false,
              };
              if (isEdit) await put(`/api/commands/${c.id}`, body);
              else await post('/api/commands', body);
              m.close();
              toast('已保存', 'ok');
              reload();
            } catch (e) { toast(e.message, 'err'); }
            finally { btn.disabled = false; }
          },
        }, '保存'),
      ],
    });
    if (!isEdit) f.name.focus();
    updatePreview();
  }

  reload().catch(e => toast(e.message, 'err'));
  return {};
}
