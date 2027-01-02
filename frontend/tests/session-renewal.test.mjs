import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { stripTypeScriptTypes } from 'node:module';

const compiled = stripTypeScriptTypes(await readFile(new URL('../src/shared/api.ts', import.meta.url), 'utf8'));
let tabs = 0;
/** Each browser tab has its own copy of the module and shares cookies and locks with the others. */
const openTab = () => import('data:text/javascript;base64,' + Buffer.from(compiled + '\n// tab ' + ++tabs).toString('base64'));

function browserLocks() {
  const pending = new Map();
  return { request: (name, work) => {
    const run = (pending.get(name) ?? Promise.resolve()).then(work);
    pending.set(name, run.catch(() => {})); return run;
  } };
}
/** Rotation as in SessionService: a used refresh token repeats its pair for 30 seconds, then ends the whole login. */
function login() {
  const server = { now: 0, live: true, access: '', tokens: new Map(), calls: [], events: [], lose: 0, status: 0, beforeRefresh: null };
  const jar = { refresh: 'r0', access: '' };
  server.tokens.set('r0', { created: -3600, pair: null });
  let issued = 0;
  server.jar = jar;
  server.fetch = async (path, options) => {
    const name = path.split('/').at(-1); server.calls.push(name);
    const { access, refresh } = jar; // Cookies are attached when the request leaves the browser.
    await new Promise((resolve) => setTimeout(resolve, 1));
    if (options.signal?.aborted) throw options.signal.reason;
    if (name === 'refresh') {
      await server.beforeRefresh?.();
      if (server.status) return new Response('', { status: server.status });
      const token = server.live && server.tokens.get(refresh);
      if (!token) return new Response('', { status: 401 });
      if (token.pair && server.now - token.used > 30) { server.live = false; return new Response('', { status: 401 }); }
      if (!token.pair && server.now - token.created >= 30) {
        token.pair = ['a' + ++issued, 'r' + issued]; token.used = server.now;
        server.tokens.set(token.pair[1], { created: server.now, pair: null, self: token.pair }); server.access = token.pair[0];
      }
      const pair = token.pair ?? token.self;
      if (server.lose) { server.lose--; throw new TypeError('Failed to fetch'); }
      [jar.access, jar.refresh] = pair;
      return Response.json({ user: { role: 'admin' }, csrfToken: 'family', accessExpiresIn: 900 });
    }
    if (name === 'logout') { server.live = false; jar.access = jar.refresh = ''; return Response.json({ signedOut: true }); }
    if (!server.live || !access || access !== server.access) return new Response('', { status: 401 });
    return Response.json(name === 'session' ? { user: { role: 'admin' }, csrfToken: 'family' } : { ok: true });
  };
  return server;
}
async function inBrowser(run, locks = browserLocks()) {
  const server = login(), fetch = globalThis.fetch, window = globalThis.window, had = Object.getOwnPropertyDescriptor(navigator, 'locks');
  Object.defineProperty(navigator, 'locks', { configurable: true, value: locks ?? undefined });
  globalThis.fetch = server.fetch; globalThis.window = { dispatchEvent: (event) => server.events.push(event.type) };
  try { await run(server); }
  finally {
    globalThis.fetch = fetch; globalThis.window = window;
    if (had) Object.defineProperty(navigator, 'locks', had); else delete navigator.locks;
  }
}

test('opening the site after the access cookie expires takes one check and one refresh', () => inBrowser(async (server) => {
  const { api, getSession } = await openTab();
  const session = await getSession();
  assert.equal(session.user.role, 'admin'); assert.equal(session.csrfToken, 'family');
  assert.deepEqual(server.calls, ['session', 'refresh']);
  assert.deepEqual(await api('/admin/status'), { ok: true });
}));

test('a signed-out visitor reaches sign-in after a dropped session request', () => inBrowser(async (server) => {
  const { getSession } = await openTab();
  server.jar.refresh = '';
  globalThis.fetch = async (path, options) => {
    if (!server.calls.length && path === '/portal/api/session') {
      server.calls.push('session');
      throw new TypeError('Failed to fetch');
    }
    return server.fetch(path, options);
  };
  await assert.rejects(getSession(), (error) => error.status === 401);
  assert.deepEqual(server.calls, ['session', 'session', 'refresh']);
}));

test('without locks between tabs the session is checked again before rotating', () => inBrowser(async (server) => {
  const { getSession } = await openTab();
  await getSession();
  assert.deepEqual(server.calls, ['session', 'session', 'refresh']);
}, null));

test('tabs waking together share one rotation and all stay signed in', () => inBrowser(async (server) => {
  const all = await Promise.all([openTab(), openTab(), openTab()]);
  const sessions = await Promise.all(all.map((tab) => tab.getSession()));
  assert.deepEqual(sessions.map((s) => s.csrfToken), ['family', 'family', 'family']);
  assert.equal(server.tokens.size, 2, 'only one new refresh token');
  await Promise.all(all.map((tab) => tab.api('/admin/status')));
  server.now = 31; // Past the repeat window, a waking tab sends the current cookie, never the used one.
  server.access = 'expired';
  await Promise.all(all.map((tab) => tab.getSession()));
  assert.equal(server.live, true); assert.equal(server.tokens.size, 3); assert.deepEqual(server.events, []);
}));

test('only a 401 starts a refresh, and a 503 while refreshing keeps the login', () => inBrowser(async (server) => {
  const { api, getSession, setCsrf } = await openTab();
  setCsrf('family');
  const working = globalThis.fetch;
  globalThis.fetch = async (path) => { server.calls.push(path.split('/').at(-1)); return new Response('', { status: 500 }); };
  await assert.rejects(getSession(), (error) => error.status === 500);
  assert.deepEqual(server.calls, ['session']);
  globalThis.fetch = working; server.status = 503;
  await assert.rejects(getSession(), (error) => error.status === 503);
  assert.deepEqual(server.events, []);
  server.status = 0;
  const seen = []; globalThis.fetch = (path, options) => { seen.push(options.headers.get('X-CSRF-Token')); return working(path, options); };
  assert.equal((await getSession()).csrfToken, 'family');
  assert.ok(seen.every((value) => value === 'family'), 'CSRF kept through the outage');
  await api('/admin/status');
}));

test('a lost refresh response keeps the login and a prompt retry receives the same pair', () => inBrowser(async (server) => {
  const { getSession, api } = await openTab();
  server.lose = 1;
  await assert.rejects(getSession(), TypeError);
  assert.deepEqual(server.calls, ['session', 'refresh']);
  assert.deepEqual(server.events, []);
  server.now = 20;
  assert.equal((await getSession()).csrfToken, 'family');
  assert.equal(server.tokens.size, 2); assert.deepEqual(await api('/admin/status'), { ok: true });
}));

test('a definitive rejection clears CSRF', () => inBrowser(async (server) => {
  const { api, getSession, setCsrf } = await openTab();
  setCsrf('family'); server.live = false;
  await assert.rejects(getSession(), (error) => error.status === 401);
  globalThis.fetch = async (_, options) => { assert.equal(options.headers.get('X-CSRF-Token'), ''); return Response.json({}); };
  await api('/admin/status');
}));

test('logout during the opening refresh waits for it and still ends the login', () => inBrowser(async (server) => {
  const { api, getSession } = await openTab();
  let logout;
  server.beforeRefresh = async () => { logout ??= api('/portal/api/logout', { method: 'POST', body: '{}' }); await new Promise((resolve) => setTimeout(resolve, 5)); };
  await getSession(); await logout;
  assert.deepEqual(server.calls, ['session', 'refresh', 'logout']);
  assert.equal(server.live, false); assert.equal(server.jar.refresh, '');
  await assert.rejects(getSession(), (error) => error.status === 401);
}));

test('a renewal that finishes after a newer login or an abort is discarded', () => inBrowser(async (server) => {
  const { getSession, setCsrf, api } = await openTab();
  setCsrf('family');
  server.beforeRefresh = async () => setCsrf('someone-else');
  await assert.rejects(getSession(), (error) => error.name === 'AbortError');
  globalThis.fetch = async (_, options) => { assert.equal(options.headers.get('X-CSRF-Token'), 'someone-else'); return Response.json({}); };
  await api('/admin/status');
  globalThis.fetch = server.fetch; server.access = 'expired'; server.now = 60; setCsrf('family');
  const abort = new AbortController(); server.beforeRefresh = async () => abort.abort();
  await assert.rejects(getSession(abort.signal), (error) => error.name === 'AbortError');
  assert.deepEqual(server.events, []);
}));
