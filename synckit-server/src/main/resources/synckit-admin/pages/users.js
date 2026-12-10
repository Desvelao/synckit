import { h, clear, bytes, date, ago, download, toast, busy, icon } from '../dom.js';

export async function render(main, ctx) {
  const { api } = ctx;
  let users = (await api.get('/admin/users')).users;
  let open = null; // id of the expanded user
  let filter = '';

  const tbody = h('tbody', {});
  const search = h('input', { type: 'search', placeholder: 'Search username', 'aria-label': 'Search users', onInput: (e) => { filter = e.target.value.trim().toLowerCase(); draw(); } });

  clear(main,
    h('header', { class: 'page-head' },
      h('div', {}, h('h1', {}, 'Users'), h('p', {}, `${users.length} accounts. The first one registered is the admin.`)),
      h('div', { class: 'inline' }, h('label', { class: 'search' }, icon('search'), search), h('a', { href: '#/settings', class: 'btn btn-primary' }, 'New sign-up invite'))),
    h('section', { class: 'table-box' },
      h('table', {},
        h('thead', {}, h('tr', {}, h('th', {}, 'Username'), h('th', {}, 'Role'), h('th', {}, 'Devices'), h('th', {}, 'Storage'), h('th', {}, 'Joined'), h('th', { class: 'actions' }, 'Actions'))),
        tbody)),
  );
  draw();

  async function reload() {
    users = (await api.get('/admin/users')).users;
    draw();
  }

  function draw() {
    const shown = users.filter((u) => !filter || u.username.includes(filter));
    clear(tbody, shown.length ? shown.flatMap((u) => rows(u)) : h('tr', {}, h('td', { colspan: '6', class: 'empty' }, 'No users match.')));
  }

  function rows(u) {
    const isOpen = open === u.id;
    const share = u.quotaBytes ? u.storageUsedBytes / u.quotaBytes : 0;
    const bar = h('div', { class: share > 0.8 ? 'bar warn' : 'bar' }, h('div', {}));
    bar.style.width = '60px'; bar.style.marginTop = '0';
    bar.firstChild.style.width = `${Math.min(100, Math.round(share * 100))}%`;
    const role = u.disabled ? h('span', { class: 'pill' }, 'Disabled') : u.isAdmin ? h('span', { class: 'pill pill-accent' }, 'Admin') : h('span', { class: 'muted' }, 'User');
    const main = h('tr', { class: isOpen ? 'expanded' : null },
      h('td', {}, h('strong', { class: u.disabled ? 'muted' : null }, u.username)),
      h('td', {}, role),
      h('td', {}, String(u.devices)),
      h('td', {},
        h('div', { class: 'inline' }, `${bytes(u.storageUsedBytes)} / ${bytes(u.quotaBytes)}`, bar),
        h('div', { class: 'muted small', title: 'Records and files of the spaces this user owns' },
          `records ${bytes(u.recordBytes ?? 0)} · files ${bytes(u.fileBytes ?? 0)}`)),
      h('td', { class: 'muted' }, date(u.createdAt)),
      h('td', { class: 'actions' }, h('button', {
        type: 'button', class: isOpen ? 'btn btn-primary' : 'btn', 'aria-expanded': String(isOpen),
        onClick: () => { open = isOpen ? null : u.id; draw(); },
      }, 'Manage')));
    if (!isOpen) return [main];
    const detailCell = h('td', { colspan: '6' });
    renderDetail(detailCell, u);
    return [main, h('tr', { class: 'expanded' }, detailCell)];
  }

  function renderDetail(cell, u) {
    const devices = h('div', {}, h('p', { class: 'muted' }, 'Loading devices…'));
    api.get(`/admin/users/${encodeURIComponent(u.id)}/devices`).then(({ devices: list }) => {
      clear(devices, list.length ? list.map((d) => h('div', { class: 'device' },
        h('span', {}, d.name, h('span', { class: 'muted small' }, ` · seen ${ago(d.lastSeen)}`)),
        h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
          if (!confirm(`Revoke "${d.name}"? It is signed out at once.`)) return;
          await api.delete(`/admin/devices/${encodeURIComponent(d.id)}`);
          toast(`Revoked ${d.name}`);
          await reload();
        }) }, 'Revoke'))) : h('p', { class: 'muted' }, 'No active devices.'));
    }).catch((e) => clear(devices, h('p', { class: 'muted' }, e.message)));

    const tokens = h('div', {}, h('p', { class: 'muted' }, 'Loading tokens…'));
    const drawTokens = () => api.get(`/admin/users/${encodeURIComponent(u.id)}/tokens`).then(({ tokens: list }) => {
      clear(tokens, list.length ? list.map((t) => h('div', { class: 'device' },
        h('span', {}, t.name, h('span', { class: 'muted small' }, ` · ${t.prefix}… · ${t.lastUsedAt ? `used ${ago(t.lastUsedAt)}` : 'never used'}`)),
        h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
          if (!confirm(`Revoke token "${t.name}" of ${u.username}? Anything using it stops working at once.`)) return;
          await api.delete(`/admin/tokens/${encodeURIComponent(t.id)}`);
          toast(`Revoked ${t.name}`);
          await drawTokens();
        }) }, 'Revoke'))) : h('p', { class: 'muted' }, 'No API tokens. Users create them on the account page (/account/).'));
    }).catch((e) => clear(tokens, h('p', { class: 'muted' }, e.message)));
    drawTokens();

    const quota = h('input', { type: 'number', min: '0', value: String(Math.round(u.quotaBytes / 1048576)), 'aria-label': 'Quota in MB' });
    quota.style.width = '110px';
    const admin = h('input', { type: 'checkbox', checked: u.isAdmin });
    const self = u.id === api.session.user.id;
    if (self) admin.disabled = true;

    const patch = (body, done) => api.patch(`/admin/users/${encodeURIComponent(u.id)}`, body).then(() => { toast(done); return reload(); });

    clear(cell, h('div', { class: 'detail' },
      h('div', {}, h('h3', {}, 'DEVICES'), devices, h('h3', {}, 'API TOKENS'), tokens),
      h('div', {},
        h('h3', {}, 'ACCOUNT'),
        h('div', { class: 'setting' }, h('label', {}, 'Quota (MB)'), h('div', { class: 'inline' }, quota,
          h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, () => patch({ quotaMb: Number(quota.value) }, 'Quota saved')) }, 'Save'),
          h('button', { type: 'button', class: 'btn', title: 'Use the server default', onClick: (e) => busy(e.target, () => patch({ quotaMb: -1 }, 'Quota reset to the default')) }, 'Default'))),
        h('label', { class: 'check' }, admin, 'Admin', self ? h('span', { class: 'muted small' }, '(you)') : null),
        h('div', { class: 'inline' },
          h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
            const pw = prompt(`New password for ${u.username} (8+ characters). All their devices are signed out.`);
            if (!pw) return;
            await api.post(`/admin/users/${encodeURIComponent(u.id)}/password`, { newPassword: pw });
            toast(`Password reset for ${u.username}`);
            await reload();
          }) }, 'Reset password'),
          h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
            const data = await api.get(`/admin/users/${encodeURIComponent(u.id)}/export`);
            download(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }), `${u.username}-export.json`);
          }) }, 'Export JSON'),
          self ? null : h('button', { type: 'button', class: u.disabled ? 'btn' : 'btn btn-danger', onClick: (e) => busy(e.target, async () => {
            if (!u.disabled && !confirm(`Disable ${u.username}? Their devices are signed out and they cannot log in.`)) return;
            await patch({ disabled: !u.disabled }, u.disabled ? `${u.username} enabled` : `${u.username} disabled`);
          }) }, u.disabled ? 'Enable account' : 'Disable account')))));

    admin.addEventListener('change', () => busy(admin, () => patch({ isAdmin: admin.checked }, admin.checked ? `${u.username} is now an admin` : `${u.username} is no longer an admin`)));
  }
}
