export interface User { id: string; username: string; displayName: string; role: 'admin' | 'viewer' | 'member'; email?: string | null }
export interface Session { user: User; csrfToken: string; accessExpiresIn?: number; passwordChangeRequired?: boolean }
let csrf = '', generation = 0;
let refreshing: Promise<Session> | null = null;
let loggingOut = false;
export function setCsrf(value: string) { if (csrf !== value) { csrf = value; generation++; } }
function superseded(): never { throw new DOMException('Login changed while the request was pending', 'AbortError'); }
export class ApiError extends Error {
  readonly status: number;
  constructor(status: number, message: string) { super(message); this.status = status; this.name = 'ApiError'; }
}
const messages: Record<number, string> = {
  400: 'Check the values and try again.',
  401: 'Sign in failed or your login was revoked. Please sign in again.',
  403: 'Access or request verification failed. Refresh and try again.',
  404: 'This record is no longer available.',
  409: 'This record changed. Refresh before trying again.',
  413: 'The request is too large.',
  429: 'Too many requests. Wait a minute before trying again.',
};
// Paths whose status codes have a more useful meaning than the general message.
const specific: Record<string, string> = {
  '401 /portal/api/login': 'Those sign-in details don’t match. Check your username or email and your password. A temporary password stops working after 24 hours.',
  '400 /portal/api/register': 'Check your username, email and password, then try again.',
  '409 /portal/api/register': 'That username or email is unavailable. Choose another.',
  '400 /portal/api/password/complete': 'Choose a password with at least 12 characters that isn’t your temporary one.',
  '401 /portal/api/password/complete': 'Your temporary password expired or was replaced. Go back and sign in again, or ask your administrator for a new one.',
  '400 /portal/api/account/password': 'Choose a password with at least 12 characters that isn’t your current one.',
  '422 /portal/api/account/password': 'Your current password is incorrect.',
  '400 /portal/api/account/email': 'Enter a complete email address.',
  '409 /portal/api/account/email': 'That email is already used by another account.',
  '422 /portal/api/account/email': 'Your current password is incorrect.',
  '400 /admin/accounts/*/email': 'Enter a complete email address.',
  '409 /admin/accounts/*/email': 'That email is already used by another account.',
};
function send(path: string, options: RequestInit = {}) {
  const headers = new Headers(options.headers);
  headers.set('X-Portal-Request', '1'); headers.set('X-Portal-Persistent', '1');
  headers.set('X-CSRF-Token', csrf);
  if (options.body !== undefined) headers.set('Content-Type', 'application/json');
  const request: RequestInit = { ...options, headers, credentials: 'same-origin', cache: 'no-store' };
  const response = fetch(path, request);
  if (path !== '/portal/api/session' || (options.method ?? 'GET').toUpperCase() !== 'GET') return response;
  return response.catch(async (error: unknown) => {
    if (!(error instanceof TypeError) || request.signal?.aborted) throw error;
    await new Promise(resolve => setTimeout(resolve, 250));
    request.signal?.throwIfAborted();
    return fetch(path, request);
  });
}
function failure(response: Response, path: string) {
  const key = response.status + ' ' + path.replace(/^(\/admin\/accounts\/)[^/]+(\/email)$/, '$1*$2');
  return new ApiError(response.status, specific[key] ?? messages[response.status] ?? `Request failed (${response.status}). Try again.`);
}
/** `expired` means the session check itself was just refused, so asking again before refreshing is only a wasted round trip. */
async function renew(expired = false) {
  if (refreshing) return refreshing;
  const expected = generation;
  const locks = typeof navigator !== 'undefined' ? navigator.locks : undefined;
  const work = async () => {
    // Another browser tab may already have renewed the shared cookies. Without a lock between tabs, always look first.
    let response = expired && locks ? undefined : await send('/portal/api/session', { signal: AbortSignal.timeout(15000) });
    if (!response || response.status === 401) {
      await response?.body?.cancel();
      response = await send('/portal/api/refresh', { method: 'POST', body: '{}', signal: AbortSignal.timeout(15000) });
    }
    if (!response.ok) {
      await response.body?.cancel();
      if (generation !== expected) superseded();
      throw failure(response, '/portal/api/refresh');
    }
    const value = await response.json() as Session;
    if (generation !== expected && value.csrfToken !== csrf) superseded();
    setCsrf(value.csrfToken);
    return value;
  };
  // Keep the earlier lock too: tabs left open from before an update share these rotating cookies.
  refreshing = (locks ? locks.request('vimal-code-login-refresh', () => locks.request('control-usage-login-refresh', work)) : work())
    .finally(() => { refreshing = null; });
  return refreshing;
}
/** Opaque access and refresh tokens stay in HttpOnly cookies. Only CSRF is readable by JavaScript. */
export async function api<T>(path: string, options: RequestInit = {}): Promise<T> {
  if (!path.startsWith('/') || path.startsWith('//') || path.includes('\\') || /[\u0000-\u0020\u007f]/.test(path)) throw new Error('A same-origin API path is required.');
  const auth = ['/portal/api/login', '/portal/api/register', '/portal/api/refresh', '/portal/api/password/forgot', '/portal/api/password/complete'].includes(path);
  const logout = path === '/portal/api/logout';
  if ((auth || logout) && refreshing) await refreshing.catch(() => {});
  if (logout) loggingOut = true;
  const initialCsrf = csrf;
  const checkIdentity = () => { if (!auth && initialCsrf && initialCsrf !== csrf) superseded(); };
  try {
    let response = await send(path, options);
    checkIdentity();
    if (response.status === 401 && !auth && (!loggingOut || logout)) {
      await response.body?.cancel();
      const checking = path === '/portal/api/session';
      let renewed: Session;
      try { renewed = await renew(checking); }
      catch (error) {
        // Connectivity/server failures preserve the login; only definitive rejection signs out.
        if (error instanceof ApiError && error.status === 401) {
          setCsrf('');
          if (path !== '/portal/api/session') window.dispatchEvent(new Event('vimal-code:session-expired'));
        }
        throw error;
      }
      checkIdentity();
      if (options.signal?.aborted) throw new DOMException('Request aborted', 'AbortError');
      if (checking) return renewed as T; // The renewal already describes the session.
      response = await send(path, options); // One retry after an authentication rejection only.
      checkIdentity();
    }
    if (!response.ok) {
      await response.body?.cancel();
      if (response.status === 401 && !auth) {
        setCsrf('');
        if (path !== '/portal/api/session') window.dispatchEvent(new Event('vimal-code:session-expired'));
      }
      throw failure(response, path);
    }
    if (logout) setCsrf('');
    if (response.status === 204) return undefined as T;
    const body = await response.text();
    return (body ? JSON.parse(body) : undefined) as T;
  } finally { if (logout) loggingOut = false; }
}
export async function getSession(signal?: AbortSignal): Promise<Session> {
  const expected = generation;
  const session = await api<Session>('/portal/api/session', { signal });
  if (signal?.aborted) throw new DOMException('Request aborted', 'AbortError');
  if (generation !== expected && session.csrfToken !== csrf) superseded();
  setCsrf(session.csrfToken);
  return session;
}
