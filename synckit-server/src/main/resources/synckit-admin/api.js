// The admin and account pages' client for the synckit JSON API (/api). Keeps the session in
// sessionStorage (gone when the tab closes), sends the protocol headers, and refreshes the access token
// once on a 401.

const PROTOCOL = '1';

export class ApiError extends Error {
  constructor(status, code, message) {
    super(message || `HTTP ${status}`);
    this.status = status;
    this.code = code;
  }
}

export class Api {
  /**
   * storageKey: where the session lives in sessionStorage. deviceLabel: the device name prefix this
   * browser registers as. requireAdmin: refuse (and revoke) a sign-in by a non-admin.
   */
  constructor({ storageKey = 'synckit.admin.session', deviceLabel = 'Admin UI', requireAdmin = true } = {}) {
    this.key = storageKey;
    this.deviceLabel = deviceLabel;
    this.requireAdmin = requireAdmin;
    this.session = JSON.parse(sessionStorage.getItem(this.key) || 'null');
    this.appSchema = 1;
    this.onSignedOut = () => {};
    this.refreshing = null;
  }

  get signedIn() { return !!this.session; }

  save(tokens) {
    this.session = tokens;
    if (tokens) sessionStorage.setItem(this.key, JSON.stringify(tokens));
    else sessionStorage.removeItem(this.key);
  }

  /** Server and app versions; needs no headers, so it runs before anything else. */
  async version() {
    const res = await fetch('/api/version');
    if (!res.ok) throw new ApiError(res.status, null, 'The server did not answer /api/version');
    const v = await res.json();
    this.appSchema = v.appSchema;
    return v;
  }

  async login(username, password) {
    const tokens = await this.request('POST', '/auth/login', { username, password, deviceName: deviceName(this.deviceLabel) }, { auth: false });
    if (this.requireAdmin && !tokens.user.isAdmin) {
      // Not an admin: revoke the device this login just created, then refuse.
      await fetch('/api/auth/logout', { method: 'POST', headers: this.headers(tokens.accessToken) }).catch(() => {});
      throw new ApiError(403, 'FORBIDDEN', 'This account is not an admin. Ask an admin, or run "admin set-admin <user>" on the server.');
    }
    this.save(tokens);
    return tokens;
  }

  async logout() {
    try { await this.request('POST', '/auth/logout'); } catch (_) { /* signing out anyway */ }
    this.save(null);
  }

  headers(token) {
    const h = { 'X-Synckit-Protocol': PROTOCOL, 'X-App-Schema': String(this.appSchema) };
    if (token) h.Authorization = `Bearer ${token}`;
    return h;
  }

  get(path) { return this.request('GET', path); }
  post(path, body) { return this.request('POST', path, body ?? {}); }
  patch(path, body) { return this.request('PATCH', path, body); }
  delete(path) { return this.request('DELETE', path); }

  /** A file or other binary answer, as a Blob. */
  blob(path) { return this.request('GET', path, undefined, { raw: true }); }

  /** Calls /api + [path]. Returns parsed JSON, null for 204, or a Blob when raw. */
  async request(method, path, body, { auth = true, raw = false, retried = false } = {}) {
    const headers = this.headers(auth ? this.session?.accessToken : null);
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const res = await fetch(`/api${path}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    if (res.status === 401 && auth && !retried && this.session) {
      await this.refresh();
      return this.request(method, path, body, { auth, raw, retried: true });
    }
    if (!res.ok) {
      let err = null;
      try { err = await res.json(); } catch (_) { /* not JSON */ }
      if (res.status === 401 && auth) { this.save(null); this.onSignedOut(); }
      throw new ApiError(res.status, err?.code, err?.message || `${method} ${path} failed (${res.status})`);
    }
    if (raw) return res.blob();
    if (res.status === 204) return null;
    const text = await res.text();
    return text ? JSON.parse(text) : null;
  }

  /** One refresh at a time: parallel 401s share it (a refresh token works once). */
  refresh() {
    if (!this.refreshing) {
      this.refreshing = (async () => {
        const res = await fetch('/api/auth/refresh', {
          method: 'POST',
          headers: { ...this.headers(null), 'Content-Type': 'application/json' },
          body: JSON.stringify({ refreshToken: this.session.refreshToken }),
        });
        if (!res.ok) { this.save(null); this.onSignedOut(); throw new ApiError(401, 'UNAUTHORIZED', 'Signed out'); }
        this.save(await res.json());
      })().finally(() => { this.refreshing = null; });
    }
    return this.refreshing;
  }
}

function deviceName(label) {
  const ua = navigator.userAgent;
  const browser = /Firefox\//.test(ua) ? 'Firefox' : /Edg\//.test(ua) ? 'Edge' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'browser';
  return `${label} (${browser})`;
}
