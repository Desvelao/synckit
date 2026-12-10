// synckit account page (/account/): any user signs in to manage personal API tokens, devices, storage
// and their password. Shares the admin UI's API client, DOM helpers and styles; no build step.
import { Api, ApiError } from './api.js';
import { h, clear, icon, toast, busy, bytes, ago, date } from './dom.js';
import { loadBranding, applyFavicon, brandMark, appName } from './branding.js';

const root = document.getElementById('app');
const api = new Api({ storageKey: 'synckit.account.session', deviceLabel: 'Account page', requireAdmin: false });
let version = null;
let branding = { showPoweredBy: true };

api.onSignedOut = () => showLogin('Your session ended. Sign in again.');

async function start() {
  try {
    [version, branding] = await Promise.all([api.version(), loadBranding()]);
    applyFavicon(branding);
  } catch (e) {
    clear(root, h('p', { class: 'boot' }, 'Cannot reach the server: ', e.message));
    return;
  }
  document.title = ['Account', appName(branding, version.app)].filter(Boolean).join(' · ');
  if (!api.signedIn) return showLogin();
  await showAccount();
}

function brand(sub, big) {
  return h('div', { class: big ? 'brand brand-big' : 'brand' },
    brandMark(branding),
    h('div', { class: 'brand-text' }, h('span', { class: 'brand-title' }, 'Account'), h('span', { class: 'brand-sub' }, sub)));
}

function showLogin(message) {
  const error = h('div', { class: 'alert', role: 'alert', hidden: !message }, icon('alert'), h('span', {}, message || ''));
  const user = h('input', { type: 'text', name: 'username', autocomplete: 'username', required: true, autofocus: true });
  const pass = h('input', { type: 'password', name: 'password', autocomplete: 'current-password', required: true });
  const submit = h('button', { type: 'submit', class: 'btn btn-primary btn-block' }, 'Sign in');
  const form = h('form', { class: 'card login-card', onSubmit: async (ev) => {
    ev.preventDefault();
    submit.disabled = true;
    error.hidden = true;
    try {
      await api.login(user.value.trim(), pass.value);
      await showAccount();
    } catch (e) {
      error.lastChild.textContent = e.message;
      error.hidden = false;
      pass.value = '';
    } finally {
      submit.disabled = false;
    }
  } },
    h('h1', {}, 'Sign in'),
    h('label', { class: 'field' }, 'Username', user),
    h('label', { class: 'field' }, 'Password', pass),
    error,
    submit,
    h('p', { class: 'muted small' }, 'Use the account of the app. Signing in registers this browser as a device; logging out revokes it.'),
  );
  clear(root, h('div', { class: 'login' },
    h('div', { class: 'login-inner' },
      brand([version && appName(branding, version.app), location.host].filter(Boolean).join(' · '), true),
      form)));
}

async function showAccount() {
  const tokens = h('section', { class: 'card stack' });
  const devices = h('section', { class: 'card stack' });
  const usage = h('section', { class: 'card stack' });
  const password = h('section', { class: 'card stack' });
  clear(root, h('div', { class: 'account' },
    h('header', { class: 'topbar' },
      brand([appName(branding, version.app), location.host].filter(Boolean).join(' · ')),
      h('div', { class: 'inline' },
        h('span', { class: 'muted' }, api.session.user.username),
        api.session.user.isAdmin ? h('a', { href: '/admin/', class: 'btn' }, 'Admin') : null,
        h('button', { type: 'button', class: 'btn', onClick: async () => { await api.logout(); showLogin(); } }, 'Log out'))),
    tokens, h('div', { class: 'row' }, devices, usage), password));
  await Promise.all([renderTokens(tokens), renderDevices(devices), renderUsage(usage)]);
  renderPassword(password, () => renderDevices(devices));
}

/** Runs [fn]; shows its error in [el] instead of throwing. */
async function guarded(el, fn) {
  try {
    await fn();
  } catch (e) {
    if (e instanceof ApiError && e.status === 401) return;
    clear(el, h('div', { class: 'alert', role: 'alert' }, icon('alert'), h('span', {}, e.message || String(e))));
  }
}

async function renderTokens(el) {
  await guarded(el, async () => {
    const { tokens } = await api.get('/me/tokens');
    const name = h('input', { type: 'text', required: true, maxlength: '100', placeholder: 'e.g. backup script', 'aria-label': 'Token name' });
    const expiry = h('select', { 'aria-label': 'Expires' },
      h('option', { value: '30' }, '30 days'),
      h('option', { value: '90', selected: true }, '90 days'),
      h('option', { value: '365' }, '1 year'),
      h('option', { value: '' }, 'Never'));
    const created = h('div', {});
    const form = h('form', { class: 'inline', onSubmit: (ev) => {
      ev.preventDefault();
      busy(ev.submitter, async () => {
        const res = await api.post('/me/tokens', { name: name.value.trim(), expiresInDays: expiry.value ? Number(expiry.value) : undefined });
        await renderTokens(el);
        showCreated(el.querySelector('.created'), res);
      });
    } },
      h('label', { class: 'field' }, 'Name', name),
      h('label', { class: 'field' }, 'Expires', expiry),
      h('button', { type: 'submit', class: 'btn btn-primary' }, 'Create token'));
    form.style.alignItems = 'flex-end';
    created.className = 'created';

    const list = tokens.length
      ? h('div', {}, tokens.map((t) => h('div', { class: 'token-row' },
        h('div', { class: 'token-meta' },
          h('strong', {}, t.name),
          h('span', { class: 'muted small' },
            h('code', {}, `${t.prefix}…`),
            ` · created ${date(t.createdAt)}`,
            ` · ${t.expiresAt ? `expires ${date(t.expiresAt)}` : 'never expires'}`,
            ` · ${t.lastUsedAt ? `used ${ago(t.lastUsedAt)}` : 'never used'}`)),
        h('button', { type: 'button', class: 'btn btn-danger', onClick: (e) => busy(e.target, async () => {
          if (!confirm(`Revoke "${t.name}"? Anything using it stops working at once.`)) return;
          await api.delete(`/me/tokens/${encodeURIComponent(t.id)}`);
          toast(`Revoked ${t.name}`);
          await renderTokens(el);
        }) }, 'Revoke'))))
      : h('p', { class: 'muted' }, 'No API tokens yet.');

    clear(el,
      h('h2', {}, 'API tokens'),
      h('p', {}, 'A token lets a script or another program use the API as you: send it as ',
        h('code', {}, 'Authorization: Bearer <token>'),
        '. It can read and change all your data, so keep it secret, give it an expiry, and revoke it when you no longer need it.'),
      form, created, list);
  });
}

function showCreated(box, res) {
  clear(box, h('div', { class: 'code-box' },
    h('strong', { class: 'small' }, `New token "${res.info.name}"`),
    h('div', { class: 'inline' }, h('code', { class: 'secret' }, res.token),
      h('button', { type: 'button', class: 'btn', onClick: async () => { await navigator.clipboard.writeText(res.token); toast('Token copied'); } }, 'Copy')),
    h('span', { class: 'small' }, 'Copy it now: it is shown only once and stored hashed.')));
}

async function renderDevices(el) {
  await guarded(el, async () => {
    const { devices } = await api.get('/devices');
    clear(el,
      h('h2', {}, 'Devices'),
      devices.length ? devices.map((d) => h('div', { class: 'device' },
        h('span', {}, d.name, h('span', { class: 'muted small' }, d.current ? ' · this browser' : ` · seen ${ago(d.lastSeen)}`)),
        d.current ? null : h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
          if (!confirm(`Sign out "${d.name}"?`)) return;
          await api.delete(`/devices/${encodeURIComponent(d.id)}`);
          toast(`Signed out ${d.name}`);
          await renderDevices(el);
        }) }, 'Sign out'))) : h('p', { class: 'muted' }, 'No devices.'));
  });
}

async function renderUsage(el) {
  await guarded(el, async () => {
    const u = await api.get('/me/usage');
    const share = u.quotaBytes ? u.usedBytes / u.quotaBytes : 0;
    const bar = h('div', { class: share > 0.8 ? 'bar warn' : 'bar' }, h('div', {}));
    bar.firstChild.style.width = `${Math.min(100, Math.round(share * 100))}%`;
    clear(el,
      h('h2', {}, 'Storage'),
      h('p', {}, h('strong', {}, bytes(u.usedBytes)), ` of ${bytes(u.quotaBytes)}`),
      bar,
      h('p', { class: 'muted small' }, `${u.recordCount} records (${bytes(u.recordBytes)}) · ${u.fileCount} files (${bytes(u.fileBytes)}). Shared spaces you own count here.`));
  });
}

function renderPassword(el, onChanged) {
  const current = h('input', { type: 'password', autocomplete: 'current-password', required: true });
  const next = h('input', { type: 'password', autocomplete: 'new-password', required: true, minlength: '8' });
  const form = h('form', { class: 'stack', onSubmit: (ev) => {
    ev.preventDefault();
    busy(ev.submitter, async () => {
      await api.post('/auth/password', { currentPassword: current.value, newPassword: next.value });
      toast('Password changed. Your other devices were signed out.');
      form.reset();
      await onChanged();
    });
  } },
    h('label', { class: 'field' }, 'Current password', current),
    h('label', { class: 'field' }, 'New password (8+ characters)', next),
    h('div', { class: 'form-actions' }, h('button', { type: 'submit', class: 'btn btn-primary' }, 'Change password')));
  clear(el, h('h2', {}, 'Password'), h('p', { class: 'muted small' }, 'Changing it signs out your other devices. API tokens keep working; revoke them above if needed.'), form);
}

start();
