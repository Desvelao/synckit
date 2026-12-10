// Hosts an app's custom page (adminUi { scriptPage(...) }): imports its ES module and calls
// `default(el, api)`. `api` is the signed-in admin's client: api.get('/admin/app/...') etc. (paths under /api).
import { h, clear, toast } from '../dom.js';

export async function render(main, { api, info }, page) {
  const host = h('div', { class: 'ext-host' }, h('p', { class: 'muted' }, 'Loading…'));
  clear(main,
    h('header', { class: 'page-head' }, h('div', {},
      h('span', { class: 'pill pill-warn' }, `${info.app} · custom page`),
      h('h1', {}, page.title))),
    host);
  main.querySelector('h1').style.marginTop = '8px';
  const mod = await import(page.href);
  if (typeof mod.default !== 'function') throw new Error(`${page.href} must export a default render(el, api) function`);
  clear(host);
  await mod.default(host, {
    get: (p) => api.get(p),
    post: (p, body) => api.post(p, body),
    patch: (p, body) => api.patch(p, body),
    delete: (p) => api.delete(p),
    blob: (p) => api.blob(p),
    toast,
    h,
    navigate: (hash) => { location.hash = hash; },
  });
}
