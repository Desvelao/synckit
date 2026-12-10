import { h, clear, num, bytes, ago, dateTime, busy, toast } from '../dom.js';
import { versionLine } from '../branding.js';

export async function render(main, { api, version, branding }) {
  const [health, stats, settings, jobList] = await Promise.all([
    fetch('/api/health').then((r) => r.json()),
    api.get('/admin/stats'),
    api.get('/admin/settings'),
    api.get('/admin/jobs'),
  ]);
  const ok = health.status === 'ok';
  const tile = (label, value, note, extra) => h('div', { class: 'card tile' }, h('div', { class: 'label' }, label), h('div', { class: 'value' }, value), extra, h('div', { class: 'note' }, note));
  const used = health.diskTotalBytes ? (health.diskTotalBytes - health.diskFreeBytes) / health.diskTotalBytes : 0;
  const bar = h('div', { class: used > 0.85 ? 'bar warn' : 'bar' }, h('div', {}));
  bar.firstChild.style.width = `${Math.round(used * 100)}%`;

  clear(main,
    h('header', { class: 'page-head' },
      h('div', {}, h('h1', {}, 'Dashboard'), h('p', {}, [location.host, versionLine(branding, version)].filter(Boolean).join(' · '))),
      h('span', { class: ok ? 'pill pill-ok' : 'pill pill-warn' }, h('span', { class: 'dot' }), ok ? 'Healthy · database up' : 'Degraded · database down')),
    h('section', { class: 'tiles', 'aria-label': 'Totals' },
      tile('Users', num(stats.users), `${num(stats.admins)} admin · ${num(stats.disabledUsers)} disabled`),
      tile('Devices', num(stats.devices), `seen in the last 7 days: ${num(stats.devicesSeen7d)}`),
      tile('Spaces', num(stats.personalSpaces + stats.sharedSpaces + stats.feeds), `${num(stats.personalSpaces)} personal · ${num(stats.sharedSpaces)} shared · ${num(stats.feeds)} feeds`),
      tile('Storage', bytes(stats.blobBytes + (stats.recordBytes ?? 0)),
        `${num(stats.blobCount)} files (${bytes(stats.blobBytes)}) · records ${bytes(stats.recordBytes ?? 0)}`
          + (health.diskFreeBytes != null ? ` · ${bytes(health.diskFreeBytes)} free on the blob volume` : ''),
        health.diskTotalBytes ? bar : null),
    ),
    h('div', { class: 'row' },
      h('section', { class: 'card' },
        h('h2', {}, 'Records by type'),
        h('table', {},
          h('thead', {}, h('tr', {}, h('th', {}, 'Type'), h('th', { class: 'num' }, 'Live'), h('th', { class: 'num' }, 'Tombstones'), h('th', {}, 'Rules'))),
          h('tbody', {}, stats.types.length
            ? stats.types.map((t) => h('tr', {}, h('td', { class: 'mono' }, t.type), h('td', { class: 'num' }, num(t.live)), h('td', { class: 'num muted' }, num(t.tombstones)), h('td', { class: 'muted' }, t.rules.join(' · ') || 'default rules')))
            : h('tr', {}, h('td', { colspan: '4', class: 'empty' }, 'No entity types registered.')))),
        h('p', { class: 'muted small' }, `Old tombstones are purged hourly. Purged up to seq ${num(stats.purgedSeq)}.`)),
      h('section', { class: 'card' },
        h('h2', {}, 'Server'),
        h('dl', { class: 'facts' },
          h('dt', {}, 'App'), h('dd', {}, `${version.app}, schema ${version.appSchema} (accepts ${version.minAppSchema}+)`),
          h('dt', {}, 'Sign-up'), h('dd', {}, settings.registration === 'open' ? 'Open' : 'Invite only'),
          h('dt', {}, 'Anonymous feeds'), h('dd', {}, settings.publicFeedsAnonymous ? 'On' : 'Off'),
          h('dt', {}, 'Default quota'), h('dd', {}, `${num(settings.defaultQuotaMb)} MB`),
          h('dt', {}, 'Current seq'), h('dd', { class: 'mono' }, num(stats.currentSeq))),
        h('p', {}, h('a', { href: '#/settings' }, 'Change settings →'))),
    ),
    jobList.jobs.length ? jobsCard(main, api, jobList.jobs, version) : null,
  );
}

/** The app's scheduled jobs: last run, result, next run and "Run now". */
function jobsCard(main, api, jobs, version) {
  const status = (j) => {
    if (!j.lastStartedAt) return h('span', { class: 'muted' }, 'never ran');
    if (j.lastError) return h('span', { class: 'pill pill-warn', title: j.lastError }, h('span', { class: 'dot' }), 'Failed');
    return h('span', { class: 'pill pill-ok' }, h('span', { class: 'dot' }), `OK · ${num(j.lastDurationMs ?? 0)} ms`);
  };
  return h('section', { class: 'card' },
    h('h2', {}, 'Scheduled jobs'),
    h('table', {},
      h('thead', {}, h('tr', {}, h('th', {}, 'Job'), h('th', {}, 'Schedule'), h('th', {}, 'Last run'), h('th', {}, 'Result'), h('th', {}, 'Next run'), h('th', { class: 'actions' }, ''))),
      h('tbody', {}, jobs.map((j) => h('tr', {},
        h('td', { class: 'mono' }, j.name),
        h('td', { class: 'muted' }, j.schedule),
        h('td', { title: j.lastStartedAt ? dateTime(j.lastStartedAt) : '' }, j.lastStartedAt ? ago(j.lastStartedAt) : '–'),
        h('td', {}, status(j), j.lastError ? h('div', { class: 'muted small' }, j.lastError) : null),
        h('td', { class: 'muted' }, j.nextRunAt <= Date.now() ? 'due now' : dateTime(j.nextRunAt)),
        h('td', { class: 'actions' }, h('button', { type: 'button', class: 'btn', onClick: (e) => busy(e.target, async () => {
          const ran = await api.post(`/admin/jobs/${encodeURIComponent(j.name)}/run`);
          toast(ran.lastError ? `${j.name} failed: ${ran.lastError}` : `${j.name} ran in ${num(ran.lastDurationMs ?? 0)} ms`, ran.lastError ? 'error' : 'ok');
          await render(main, { api, version });
        }) }, 'Run now')))))),
    h('p', { class: 'muted small' }, 'Declared in the app with syncServer { jobs { } }. Each run is one transaction; a failed run is rolled back.'));
}
