// The app's branding from GET /api/branding (`branding { }` in the app's syncServer block): name, logo, favicon and
// version. A field that is absent keeps synckit's default; an empty string hides it. Shared with the account page.

const DEFAULTS = { showPoweredBy: true };

export async function loadBranding() {
  try {
    const res = await fetch('/api/branding');
    return res.ok ? { ...DEFAULTS, ...(await res.json()) } : DEFAULTS;
  } catch (_) {
    return DEFAULTS;
  }
}

/** The app's name, or [fallback] when the app sets none ("" when it hides it). */
export const appName = (b, fallback) => (b.name ?? fallback);

/** Points the page's favicon at the app's, if it has one. */
export function applyFavicon(b) {
  if (!b.faviconUrl) return;
  let link = document.querySelector('link[rel="icon"]');
  if (!link) {
    link = document.createElement('link');
    link.rel = 'icon';
    document.head.append(link);
  }
  link.href = b.faviconUrl;
}

/** The mark before the brand text: the app's logo, synckit's letter mark, or nothing when hidden. */
export function brandMark(b, letter = 's') {
  if (b.logoUrl === '') return null;
  if (b.logoUrl) {
    const img = document.createElement('img');
    img.className = 'brand-logo';
    img.src = b.logoUrl;
    img.alt = '';
    return img;
  }
  const mark = document.createElement('div');
  mark.className = 'brand-mark';
  mark.setAttribute('aria-hidden', 'true');
  mark.textContent = letter;
  return mark;
}

/** "PriceTracker 1.2.0 · synckit 0.2.0 · protocol 1", each part only when shown. */
export function versionLine(b, version) {
  const parts = [];
  if (b.version) parts.push(b.name ? `${b.name} ${b.version}` : b.version);
  if (b.showPoweredBy && version) parts.push(`synckit ${version.synckit} · protocol ${version.protocol}`);
  return parts.join(' · ');
}
