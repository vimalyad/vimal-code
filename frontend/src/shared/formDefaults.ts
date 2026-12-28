/** Never reuse labels that are still visible in history (for example, revoked keys). */
export function nextNumberedName(prefix: string, existing: string[], available: (name: string) => boolean = () => true) {
  const used = new Set(existing.map(value => value.trim().toLowerCase()));
  for (let i = 1; ; i++) {
    const name = `${prefix} ${i}`;
    if (!used.has(name.toLowerCase()) && available(name)) return name;
  }
}

export function subscriptionAccountDefaults(kind: string, deployments: { id: string; name: string; account: string; credentialFile: string | null }[]) {
  const used = new Set(deployments.flatMap(row => [row.id, row.account, row.credentialFile]));
  const slug = (name: string) => name.toLowerCase().replace(' ', '-');
  const path = (id: string) => `/run/control-usage-extra/${id}`;
  const name = nextNumberedName(kind === 'codex' ? 'Codex' : 'Claude', deployments.map(row => row.name), candidate => {
    const id = slug(candidate);
    return !used.has(id) && !used.has(path(id));
  });
  const id = slug(name);
  return { name, id, account: id, credential: path(id) };
}
