// Renders an app's declarative table page (adminUi { tablePage(...) }) from /api/admin/ui/pages/<id>.
import { h, clear, num, toast, busy, icon } from '../dom.js';

export async function render(main, { api, info }, page) {
  let q = '';
  let pageNo = 1;
  const search = h('input', { type: 'search', placeholder: 'Search', 'aria-label': 'Search' });
  let timer;
  search.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(() => { q = search.value.trim(); pageNo = 1; load(); }, 250); });
  const head = h('header', { class: 'page-head' });
  const box = h('section', { class: 'table-box' });
  clear(main, head, box);
  await load();

  async function load() {
    const p = new URLSearchParams({ page: String(pageNo) });
    if (q) p.set('q', q);
    const t = await api.get(`/admin/ui/pages/${encodeURIComponent(page.id)}?${p}`);
    const pageActions = t.actions.filter((a) => !a.perRow);
    const rowActions = t.actions.filter((a) => a.perRow);
    clear(head,
      h('div', {},
        h('span', { class: 'pill pill-warn' }, `${info.app} · table page`),
        h('h1', {}, t.title),
        t.description ? h('p', {}, t.description) : null),
      h('div', { class: 'inline' }, h('label', { class: 'search' }, icon('search'), search),
        pageActions.map((a) => h('button', { type: 'button', class: 'btn btn-primary', onClick: (e) => run(e.target, a, null) }, a.label))));
    head.querySelector('h1').style.marginTop = '8px';
    const pages = Math.max(1, Math.ceil(t.total / t.pageSize));
    clear(box,
      h('table', {},
        h('thead', {}, h('tr', {}, t.columns.map((c) => h('th', {}, c)), rowActions.length ? h('th', { class: 'actions' }, 'Actions') : null)),
        h('tbody', {}, t.rows.length ? t.rows.map((r) => h('tr', {},
          r.cells.map((c) => h('td', {}, c)),
          rowActions.length ? h('td', { class: 'actions' }, h('span', { class: 'inline' }, rowActions.map((a) => h('button', { type: 'button', class: 'btn', onClick: (e) => run(e.target, a, r.id) }, a.label)))) : null))
          : h('tr', {}, h('td', { colspan: String(t.columns.length + (rowActions.length ? 1 : 0)), class: 'empty' }, q ? 'No rows match.' : 'Nothing here yet.')))),
      h('div', { class: 'table-foot' },
        h('span', {}, `${num(t.rows.length)} of ${num(t.total)} rows`),
        h('span', { class: 'inline' },
          h('button', { type: 'button', class: 'btn', disabled: pageNo <= 1, onClick: () => { pageNo--; load(); } }, 'Previous'),
          `Page ${pageNo} of ${pages}`,
          h('button', { type: 'button', class: 'btn', disabled: pageNo >= pages, onClick: () => { pageNo++; load(); } }, 'Next'))));
  }

  async function run(button, action, rowId) {
    if (action.confirm && !confirm(action.confirm)) return;
    await busy(button, async () => {
      const res = await api.post(`/admin/ui/pages/${encodeURIComponent(page.id)}/actions/${encodeURIComponent(action.id)}`, { rowId });
      toast(res?.message || `${action.label}: done`);
      await load();
    });
  }
}
