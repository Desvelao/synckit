// The demo app's custom admin page. synckit's admin shell imports this module and calls
// render(el, api); api.get() calls the JSON API (/api/...) as the signed-in admin.
export default async function render(el, api) {
  const { h } = api;
  const notebooks = await api.get('/admin/app/notebooks');
  const kinds = ['all', 'shared', 'public feed', 'members feed', 'personal'];
  let filter = 'all';
  const chips = h('div', { class: 'inline' });
  const grid = h('div', { class: 'tiles' });
  el.append(chips, grid);
  draw();

  function draw() {
    chips.replaceChildren(...kinds.map((k) => {
      const n = k === 'all' ? notebooks.length : notebooks.filter((b) => b.sharing === k).length;
      return h('button', { type: 'button', class: k === filter ? 'btn btn-dark' : 'btn', 'aria-pressed': String(k === filter),
        onClick: () => { filter = k; draw(); } }, `${k[0].toUpperCase()}${k.slice(1)} ${n}`);
    }));
    const shown = notebooks.filter((b) => filter === 'all' || b.sharing === filter);
    grid.replaceChildren(...(shown.length ? shown.map(card) : [h('p', { class: 'muted' }, 'No notebooks yet.')]));
  }

  function card(b) {
    const pill = b.sharing === 'personal' ? 'pill' : b.sharing === 'shared' ? 'pill pill-accent' : 'pill pill-warn';
    return h('article', { class: 'card stack' },
      h('div', { class: 'inline' }, h('h2', {}, b.name), h('span', { class: pill }, b.sharing)),
      h('span', { class: 'muted' }, `Owner ${b.owner} · ${b.members} member${b.members === 1 ? '' : 's'} · in "${b.space}"`),
      h('span', {}, h('strong', {}, String(b.notes)), b.notes === 1 ? ' note' : ' notes'),
      h('a', { href: '#/records' }, 'Open records →'));
  }
}
