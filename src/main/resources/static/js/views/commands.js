// 命令库视图（F5）：CRUD + 共享命令（ADMIN）+ 占位符提示
import { get, post, put, del } from '../api.js';
import { el, toast, modal, confirmDialog, fmtTime } from '../ui.js';

export function render(root, api) {
  const isAdmin = api.me.role === 'ADMIN';
  const tableWrap = el('div', { class: 'tbl-wrap' });
  const panel = el('div', { class: 'panel', style: { margin: 0, height: '100%', display: 'flex', flexDirection: 'column' } },
    el('div', { class: 'panel-head' },
      el('h2', {}, '命令库'),
      el('span', { class: 'hint' }, '支持 {{变量}} 占位符，发送时弹窗填写'),
      el('div', { class: 'spacer' }),
      el('button', { class: 'btn btn-primary', onclick: () => openForm(null) }, '+ 新增命令'),
    ),
    tableWrap,
  );
  root.append(el('div', { class: 'page' }, panel));

  async function reload() {
    const list = await get('/api/commands');
    tableWrap.replaceChildren(el('table', { class: 'tbl' },
      el('thead', {}, el('tr', {},
        ['名称', '内容', '范围', '标签', '使用次数', '最近使用', '操作'].map(t => el('th', {}, t)))),
      el('tbody', {},
        list.map(c => el('tr', {},
          el('td', {}, el('b', {}, c.name), c.remark ? el('div', { class: 'hint' }, c.remark) : null),
          el('td', { class: 'mono', style: { maxWidth: 380, whiteSpace: 'pre-wrap', fontSize: 12 } }, c.content),
          el('td', {}, el('span', { class: `badge ${c.shared ? 'blue' : 'gray'}` }, c.shared ? '共享' : '个人')),
          el('td', {}, c.tags || '-'),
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
    if (!list.length) tableWrap.append(el('div', { class: 'hint', style: { padding: 16 } }, '暂无命令，点击右上角新增'));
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
    const sharedCb = el('input', { type: 'checkbox', checked: (c?.shared || !isAdmin) ? '' : null, disabled: !isAdmin ? '' : null });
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
          onclick: async () => {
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
