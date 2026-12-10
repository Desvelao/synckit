import { h, clear, num, bytes, ago, download, busy } from '../dom.js';

export async function render(main, { api }) {
  const stats = await api.get('/admin/stats');
  const type = h('select', {}, h('option', { value: '' }, 'All types'), stats.types.map((t) => h('option', { value: t.type }, t.type)));
  const owner = h('input', { type: 'text', placeholder: 'username' });
  const q = h('input', { type: 'search', placeholder: 'text in the payload' });
  const dead = h('input', { type: 'checkbox' });
  owner.style.width = '150px'; q.style.width = '220px';

  const tbody = h('tbody', {});
  const foot = h('div', { class: 'table-foot' });
  const detail = h('aside', { class: 'card stack', 'aria-label': 'Record detail' }, h('p', { class: 'muted' }, 'Select a record to see its payload.'));
  detail.style.flex = '2 1 320px';
  let rows = [];
  let before = null;
  let selected = null;

  clear(main,
    h('header', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Records'), h('p', {}, 'Read-only view of synced data, newest first. Edits happen in the apps.'))),
    h('form', { class: 'filters', onSubmit: (ev) => { ev.preventDefault(); load(true); } },
      h('label', { class: 'field' }, 'Type', type),
      h('label', { class: 'field' }, 'Owner', owner),
      h('label', { class: 'field' }, 'Payload contains', q),
      h('label', { class: 'check' }, dead, 'Show tombstones'),
      h('button', { type: 'submit', class: 'btn btn-dark' }, 'Filter')),
    h('div', { class: 'row' },
      (() => { const box = h('section', { class: 'table-box' }, h('table', {},
        h('thead', {}, h('tr', {}, h('th', {}, 'Seq'), h('th', {}, 'Record'), h('th', {}, 'Space'), h('th', {}, 'By'), h('th', {}, 'Updated'))), tbody), foot);
        box.style.flex = '3 1 480px'; return box; })(),
      detail));
  await load(true);

  async function load(reset) {
    const p = new URLSearchParams();
    if (type.value) p.set('type', type.value);
    if (owner.value.trim()) p.set('owner', owner.value.trim());
    if (q.value.trim()) p.set('q', q.value.trim());
    if (dead.checked) p.set('deleted', 'true');
    if (!reset && before) p.set('before', String(before));
    p.set('limit', '25');
    const res = await api.get(`/admin/records?${p}`);
    rows = reset ? res.records : rows.concat(res.records);
    before = res.before ?? null;
    if (reset) selected = null;
    draw();
  }

  function title(r) {
    const f = r.record.fields || {};
    const t = f.title ?? f.name ?? f.label;
    return typeof t === 'string' && t ? t : r.record.deleted ? '(deleted)' : r.record.id;
  }

  function draw() {
    clear(tbody, rows.length ? rows.map((r) => {
      const key = `${r.record.spaceId}/${r.record.type}/${r.record.id}`;
      const tr = h('tr', { class: key === selected ? 'clickable selected' : 'clickable', tabindex: '0',
        onClick: () => { selected = key; draw(); show(r); },
        onKeydown: (e) => { if (e.key === 'Enter') { selected = key; draw(); show(r); } } },
        h('td', { class: 'mono' }, num(r.record.serverSeq)),
        h('td', {}, h('div', {}, h('strong', {}, title(r))), h('div', { class: 'mono muted small' }, `${r.record.type} · ${r.record.id}`)),
        h('td', {}, r.spaceName, ' ', h('span', { class: 'muted' }, r.spaceKind === 'personal' ? `(${r.owner})` : '(shared)')),
        h('td', {}, r.record.updatedBy ?? '–'),
        h('td', { class: 'muted nowrap' }, ago(r.record.updatedAt)));
      return tr;
    }) : h('tr', {}, h('td', { colspan: '5', class: 'empty' }, 'No records match.')));
    const more = h('button', { type: 'button', class: 'btn', disabled: !before, onClick: (e) => busy(e.target, () => load(false)) }, 'Older');
    clear(foot, h('span', {}, `${num(rows.length)} records`), more);
  }

  function show(r) {
    const rec = r.record;
    clear(detail,
      h('div', { class: 'inline' }, h('h2', {}, title(r)), h('span', { class: 'mono muted small' }, `seq ${num(rec.serverSeq)}`)),
      h('dl', { class: 'facts' },
        h('dt', {}, 'Type'), h('dd', { class: 'mono' }, rec.type),
        h('dt', {}, 'Id'), h('dd', { class: 'mono' }, rec.id),
        h('dt', {}, 'Space'), h('dd', {}, `${r.spaceName} (${r.spaceKind}, owner ${r.owner})`),
        h('dt', {}, 'Last change'), h('dd', {}, `${rec.updatedBy ?? '–'}, ${ago(rec.updatedAt)}`),
        rec.deleted ? [h('dt', {}, 'State'), h('dd', {}, h('span', { class: 'pill pill-warn' }, 'Tombstone'))] : null),
      h('div', {}, h('h3', {}, 'PAYLOAD'), h('pre', { class: 'json' }, JSON.stringify(rec.fields, null, 2))),
      rec.attachments?.length ? h('div', { class: 'stack' }, h('h3', {}, 'ATTACHMENTS'), rec.attachments.map((a) => attachment(a))) : null);
  }

  function attachment(a) {
    const box = h('div', { class: 'stack' });
    const row = h('div', { class: 'attachment' },
      h('span', {}, h('strong', {}, a.name), ` · ${a.mimeType ?? 'file'} · ${bytes(a.size)}`),
      h('span', { class: 'inline' },
        a.mimeType?.startsWith('image/') ? h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
          const blob = await api.blob(`/blobs/${a.sha256}`);
          const img = h('img', { class: 'preview', alt: a.name });
          img.src = URL.createObjectURL(blob);
          box.append(img);
          e.target.remove();
        }) }, 'Preview') : null,
        h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => download(await api.blob(`/blobs/${a.sha256}`), a.name)) }, 'Download')));
    box.prepend(row);
    return box;
  }
}
