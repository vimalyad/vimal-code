export const usage = [
  ['usage/leaderboard', 'Leaderboard'],
  ['usage/plan-allowance', 'Plan allowance'],
  ['usage/sessions', 'Sessions'],
  ['usage/metrics', 'Metrics'],
] as const;
export const groups = [
  [
    'Access',
    [
      ['settings/access-requests', 'Access requests'],
      ['settings/password-resets', 'Password resets'],
      ['settings/accounts', 'Portal accounts & sessions'],
      ['settings/audit-log', 'Audit log'],
      ['settings/my-account', 'Your account'],
    ],
  ],
  [
    'Keys & policy',
    [
      ['settings/profiles', 'Profiles'],
      ['settings/members', 'Members & keys'],
      ['settings/managed-keys', 'Managed keys'],
      ['settings/virtual-keys', 'Virtual keys'],
    ],
  ],
  [
    'Routing',
    [
      ['settings/subscription-accounts', 'Subscription accounts'],
      ['settings/routing-rules', 'Routing rules'],
      ['settings/model-mapping', 'Model mapping'],
    ],
  ],
  [
    'Paid API',
    [
      ['settings/budget', 'Budget & spend'],
      ['settings/model-prices', 'Model prices'],
      ['settings/session-summaries', 'Session summaries'],
    ],
  ],
  [
    'Integrations',
    [
      ['settings/connectors', 'Connectors'],
      ['settings/claude-code', 'Claude Code setup'],
    ],
  ],
  [
    'System',
    [
      ['settings/health', 'Health'],
      ['settings/backups', 'Backups & recovery'],
      ['settings/diagnostics', 'Diagnostics'],
      ['settings/gateway-status', 'Gateway status'],
    ],
  ],
  ['Help', [['settings/guide', 'Admin guide & MCP']]],
] as const;
const settingsKeywords: Partial<Record<(typeof groups)[number][1][number][0], string>> = {
  'settings/accounts': 'users login email temporary password',
  'settings/password-resets': 'forgot recovery temporary password',
  'settings/my-account': 'change password email login',
  'settings/virtual-keys': 'direct openai models provision',
  'settings/members': 'gateway keys access profile',
  'settings/managed-keys': 'gateway tokens',
  'settings/subscription-accounts': 'claude codex oauth',
  'settings/model-mapping': 'opus sonnet haiku',
  'settings/budget': 'billing cost cap limits',
  'settings/model-prices': 'pricing rates tokens',
  'settings/session-summaries': 'recap summarization',
  'settings/backups': 'restore storage drive',
  'settings/health': 'status uptime',
};

export function findSettings(query: string) {
  const terms = query.trim().toLowerCase().split(/\s+/).filter(Boolean);
  return groups.flatMap(([group, links]) => {
    const matches = links.filter(([id, label]) => {
      const text = `${group} ${label} ${settingsKeywords[id] ?? ''}`.toLowerCase();
      return terms.every(term => text.includes(term));
    });
    return matches.length ? [[group, matches] as const] : [];
  });
}

export const tabs = [
  ['overview', 'Overview'],
  ['requests', 'Requests'],
  ['usage', 'Usage'],
  ['members', 'Members'],
  ['keys', 'Profiles'],
  ['settings', 'Settings'],
] as const;
export const destinations = [...tabs, ...usage, ...groups.flatMap(([, links]) => [...links])];
export type Page = (typeof destinations)[number][0];
const aliases = new Map<string, Page>(
  Object.entries({
    usage: 'usage/leaderboard',
    // The Overview already shows usage by route.
    'usage/by-route': 'overview',
    settings: 'settings/access-requests',
    activity: 'requests',
    accounting: 'usage/leaderboard',
    'usage/value': 'usage/leaderboard',
    leaderboard: 'usage/leaderboard',
    metrics: 'usage/metrics',
    sessions: 'usage/sessions',
    'my-keys': 'settings/managed-keys',
    approvals: 'settings/access-requests',
    accounts: 'settings/accounts',
    profiles: 'settings/profiles',
    'virtual-keys': 'settings/virtual-keys',
    routing: 'settings/subscription-accounts',
    openai: 'settings/budget',
    connectors: 'settings/connectors',
    operations: 'settings/health',
    connection: 'settings/claude-code',
    guide: 'settings/guide',
  } as const),
);
const itemPages: readonly Page[] = ['keys', 'settings/profiles', 'settings/members', 'settings/accounts', 'settings/managed-keys', 'settings/subscription-accounts'];
/** `#/<page>/<item>` opens one profile, member or account on its page. */
export function resolveRoute(hash: string): { page: Page; item: string } {
  const id = hash.replace(/^#(?:view\/|\/)?/, '');
  const page = aliases.get(id) ?? destinations.find(([path]) => path === id)?.[0];
  if (page) return { page, item: '' };
  const parent = itemPages.find((path) => id.startsWith(path + '/'));
  if (!parent) return { page: 'overview', item: '' };
  try {
    return { page: parent, item: decodeURIComponent(id.slice(parent.length + 1)) };
  } catch {
    return { page: parent, item: '' };
  }
}
export const resolvePage = (hash: string): Page => resolveRoute(hash).page;
export const link = (page: Page, item = '') => '#/' + page + (item && '/' + encodeURIComponent(item));
