// synckit admin: sign-in, the shell (sidebar + page) and hash routing (#/users, #/page/<id>, ...).
import { Api, ApiError } from './api.js';
import { h, clear, icon, toast } from './dom.js';
import { loadBranding, applyFavicon, brandMark, appName, versionLine } from './branding.js';
import * as dashboard from './pages/dashboard.js';
import * as users from './pages/users.js';
import * as settings from './pages/settings.js';
import * as records from './pages/records.js';
import * as tablePage from './pages/table.js';
import * as scriptPage from './pages/script.js';

const root = document.getElementById('app');
const api = new Api();
let version = null;
let info = null;
let branding = { showPoweredBy: true };

const CORE = [
  { hash: '#/', title: 'Dashboard', page: dashboard },
  { hash: '#/users', title: 'Users', page: users },
  { hash: '#/settings', title: 'Invites & settings', page: settings },
  { hash: '#/records', title: 'Records', page: records },
];

api.onSignedOut = () => showLogin('Your session ended. Sign in again.');

async function start() {
  try {
    [version, branding] = await Promise.all([api.version(), loadBranding()]);
    applyFavicon(branding);
  } catch (e) {
    clear(root, h('p', { class: 'boot' }, 'Cannot reach the synckit server: ', e.message));
    return;
  }
  if (!api.signedIn) return showLogin();
  try {
    info = await api.get('/admin/ui');
  } catch (e) {
    if (e instanceof ApiError && e.status === 403) { await api.logout(); return showLogin('Only admins can use this page.'); }
    if (e instanceof ApiError && e.status === 401) return showLogin();
    clear(root, h('p', { class: 'boot' }, e.message));
    return;
  }
  document.title = info.title;
  route();
}

function showLogin(message) {
  document.title = `Sign in · ${[appName(branding, 'synckit'), 'admin'].filter(Boolean).join(' ')}`;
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
      location.hash = '#/';
      await start();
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
    h('p', { class: 'muted small' }, 'Signing in registers this browser as a device of your account. Logging out revokes it. Only admins can use this page.'),
  );
  clear(root, h('div', { class: 'login' },
    h('div', { class: 'login-inner' },
      brand(version ? `${version.app} · ${location.host}` : location.host, true),
      form,
      h('p', { class: 'muted small center' }, versionLine(branding, version)),
    )));
}

function brand(sub, big) {
  return h('div', { class: big ? 'brand brand-big' : 'brand' },
    brandMark(branding),
    h('div', { class: 'brand-text' }, h('span', { class: 'brand-title' }, info?.title || `${appName(branding, 'synckit')} admin`.trim()), h('span', { class: 'brand-sub' }, sub)));
}

function nav(current) {
  const link = (hash, title, extra) => h('a', { href: hash, class: 'nav-link', 'aria-current': hash === current ? 'page' : null, ...extra }, title);
  const appPages = info.pages.map((p) => p.kind === 'link'
    ? h('a', { href: p.href, class: 'nav-link', target: '_blank', rel: 'noopener' }, p.title, ' ', icon('ext'))
    : link(`#/page/${encodeURIComponent(p.id)}`, p.title));
  return h('nav', { class: 'sidebar', 'aria-label': 'Admin' },
    brand(`${info.app} · schema ${info.appSchema}`),
    h('span', { class: 'nav-section' }, 'CORE'),
    CORE.map((c) => link(c.hash, c.title)),
    appPages.length ? [h('span', { class: 'nav-section' }, info.app.toUpperCase()), appPages] : null,
    h('div', { class: 'nav-foot' },
      h('a', { href: '/account/', class: 'muted', title: 'Your API tokens, devices and password' }, api.session.user.username),
      h('button', { type: 'button', class: 'linkish', onClick: async () => { await api.logout(); showLogin(); } }, 'Log out')),
  );
}

async function route() {
  if (!api.signedIn || !info) return;
  const hash = location.hash || '#/';
  const main = h('main', { class: 'main', tabindex: '-1' });
  let target = CORE.find((c) => c.hash === hash);
  let current = target?.hash;
  let render = target && ((el) => target.page.render(el, ctx()));
  const m = hash.match(/^#\/page\/(.+)$/);
  if (!target && m) {
    const page = info.pages.find((p) => p.id === decodeURIComponent(m[1]));
    if (page?.kind === 'table') render = (el) => tablePage.render(el, ctx(), page);
    if (page?.kind === 'script') render = (el) => scriptPage.render(el, ctx(), page);
    current = hash;
  }
  if (!render) { location.hash = '#/'; return; }
  clear(root, h('div', { class: 'shell' }, nav(current), main));
  try {
    await render(main);
  } catch (e) {
    clear(main, h('div', { class: 'alert', role: 'alert' }, icon('alert'), h('span', {}, e.message || String(e))));
  }
  main.focus({ preventScroll: true });
}

function ctx() {
  return { api, info, version, branding, toast, go: (hash) => { location.hash = hash; } };
}

window.addEventListener('hashchange', route);
start();
