// A one-time response belongs to the mounted form. Keep only a request count and its route
// here, never the response. Re-push the route so Back works normally after completion.
let pending = 0;
let route = '';

export async function whileIssuingKey<T>(work: () => Promise<T>): Promise<T> {
  if (!pending++) route = location.hash;
  try {
    return await work();
  } finally {
    pending--;
  }
}

export function whileIssuingAdminKey<T>(path: string, method: string, work: () => Promise<T>): Promise<T> {
  const issuesKey = path === '/admin/direct-api-keys' || path.startsWith('/admin/api/managed-keys/');
  return method === 'POST' && issuesKey ? whileIssuingKey(work) : work();
}

export function keepKeysMounted() {
  if (!pending) return false;
  if (location.hash !== route) history.pushState(null, '', route);
  return true;
}
