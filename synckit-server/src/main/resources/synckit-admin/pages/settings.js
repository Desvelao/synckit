import { h, clear, dateTime, toast, busy } from '../dom.js';

export async function render(main, { api }) {
  let s = await api.get('/admin/settings');

  const mode = (value, label) => h('label', {}, h('input', { type: 'radio', name: 'registration', value, checked: s.registration === value }), label);
  const anon = h('input', { type: 'checkbox', checked: s.publicFeedsAnonymous });
  anon.style.width = '20px'; anon.style.height = '20px';
  const quota = h('input', { type: 'number', min: '0', value: String(s.defaultQuotaMb), 'aria-label': 'Default quota in MB' });
  quota.style.width = '100px';
  const form = h('form', { class: 'card stack', onSubmit: (ev) => { ev.preventDefault(); save(ev.submitter); } },
    h('h2', {}, 'Server settings'),
    h('fieldset', { class: 'stack' },
      h('legend', {}, h('strong', {}, 'Sign-up')),
      h('div', { class: 'segmented' }, mode('invite', 'Invite only'), mode('open', 'Open')),
      h('p', { class: 'muted small' }, 'Invite only: new accounts need a one-time code from the right. Open: anyone who can reach the server.')),
    h('label', { class: 'setting' },
      h('span', {}, h('strong', {}, 'Anonymous public feeds'), h('span', { class: 'muted' }, 'Visitors who are not signed in can read public feeds.')), anon),
    h('label', { class: 'setting' },
      h('span', {}, h('strong', {}, 'Default storage quota'), h('span', { class: 'muted' }, 'Per user, unless set on the user.')),
      h('span', { class: 'inline' }, quota, 'MB')),
    h('div', { class: 'form-actions' },
      h('button', { type: 'button', class: 'btn', onClick: () => render(main, { api }) }, 'Discard'),
      h('button', { type: 'submit', class: 'btn btn-primary' }, 'Save settings')));
  form.querySelector('fieldset').style.cssText = 'border:0;margin:0;padding:0';

  async function save(button) {
    await busy(button, async () => {
      s = await api.patch('/admin/settings', {
        registration: form.querySelector('input[name=registration]:checked').value,
        publicFeedsAnonymous: anon.checked,
        defaultQuotaMb: Number(quota.value),
      });
      toast('Settings saved');
    });
  }

  const hours = h('select', {}, h('option', { value: '24' }, '24 hours'), h('option', { value: '168', selected: true }, '7 days'), h('option', { value: '720' }, '30 days'));
  const result = h('div', {});
  const invite = h('section', { class: 'card stack' },
    h('h2', {}, 'Sign-up invite'),
    h('p', {}, 'A code lets one person create an account. Share it by message; it works once.'),
    h('div', { class: 'inline' }, h('label', { class: 'field' }, 'Valid for', hours),
      h('button', { type: 'button', class: 'btn btn-primary', onClick: (e) => busy(e.target, async () => {
        const inv = await api.post('/admin/invites', { expiresInHours: Number(hours.value) });
        const code = inv.code.replace(/(.{4})(.{4})(.*)/, '$1-$2-$3');
        clear(result, h('div', { class: 'code-box' },
          h('strong', { class: 'small' }, `New code · valid until ${dateTime(inv.expiresAt)}`),
          h('div', { class: 'inline' }, h('code', {}, code),
            h('button', { type: 'button', class: 'btn', onClick: async () => { await navigator.clipboard.writeText(inv.code); toast('Code copied'); } }, 'Copy')),
          h('span', { class: 'small' }, 'Shown once. Codes are stored hashed and cannot be listed later.')));
      }) }, 'Create code')),
    result);
  invite.querySelector('.inline').style.alignItems = 'flex-end';

  clear(main,
    h('header', { class: 'page-head' }, h('div', {}, h('h1', {}, 'Invites & settings'),
      h('p', {}, 'Changes apply at once, no redeploy. Environment variables only set the first values.'))),
    h('div', { class: 'row' }, form, invite));
}
