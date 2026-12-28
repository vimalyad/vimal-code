/** A local suggestion only. The server is responsible for uniqueness. */
export function suggestUsername(displayName: string): string {
  const value = displayName.normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase()
    .replace(/[^a-z0-9]+/g, '.').replace(/^\.+|\.+$/g, '').slice(0, 40).replace(/\.+$/g, '');
  return value.length >= 3 ? value : '';
}
