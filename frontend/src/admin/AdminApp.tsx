import ConnectionSetup from '../shared/ConnectionSetup';
import { Suspense, useEffect, useRef, useState } from 'react';
import RouteErrorBoundary from '../shared/RouteErrorBoundary';
import { splitPage } from '../shared/page';
import { keepKeysMounted } from '../shared/keyNavigation';
import { ApiError, getSession } from '../shared/api';
import type { Session, User } from '../shared/api';
import AccountSettings, { EmailReminder } from '../shared/AccountSettings';
import { Heading, Loading, Notice, Panel, pretty, text, useMutation, useResource } from './ui';
import type { Row } from './ui';
import { Header, Tabs } from '../shared/design/Shell';
import { destinations, findSettings, groups, link, resolveRoute, tabs, usage, type Page } from './navigation';
const Broker = splitPage(() => import('./Broker'));
const AdminDirectKeys = splitPage(() => import('./AdminDirectKeys'));
const VirtualKeyReviews = splitPage(() => import('./VirtualKeyReviews'));
const UsageWorkspace = splitPage(() => import('../shared/UsageWorkspace'));
const PlanAllowance = splitPage(() => import('./QuotaUsage'));
const AccountSummary = splitPage(() => import('./QuotaUsage').then((module) => ({ default: module.AccountSummary })));
const Metrics = splitPage(() => import('./Metrics'));
const RequestExplorer = splitPage(() => import('./RequestExplorer'));
const Operations = splitPage(() => import('./Operations'));
const Connectors = splitPage(() => import('./Connectors'));
const Profiles = splitPage(() => import('./Profiles'));
const ProfileOverview = splitPage(() => import('./MyKeys'));
const ManagedKeys = splitPage(() => import('./MyKeys').then((module) => ({ default: module.ManagedKeys })));
const Members = splitPage(() => import('./Management').then((module) => ({ default: module.Members })));
const MemberDirectory = splitPage(() => import('./Management').then((module) => ({ default: module.MemberDirectory })));
const Approvals = splitPage(() => import('./Management').then((module) => ({ default: module.Approvals })));
const Accounts = splitPage(() => import('./Management').then((module) => ({ default: module.Accounts })));
const AuditLog = splitPage(() => import('./Management').then((module) => ({ default: module.AuditLog })));
const PasswordResets = splitPage(() => import('./AccountRecovery').then((module) => ({ default: module.PasswordResets })));
const ResetNotice = splitPage(() => import('./AccountRecovery').then((module) => ({ default: module.ResetNotice })));
const AdminGuide = splitPage(() => import('./AdminGuide'));
const Sessions = splitPage(() => import('./Sessions').then((module) => ({ default: module.Sessions })));
const Routing = splitPage(() => import('./Routing'));
const OpenAIApi = splitPage(() => import('./Sessions').then((module) => ({ default: module.OpenAIApi })));
/** The code each page needs before it can ask for its data. */
const views: Partial<Record<Page, { preload: () => Promise<void> }[]>> = {
  overview: [ResetNotice, UsageWorkspace, AccountSummary],
  requests: [RequestExplorer],
  members: [MemberDirectory],
  keys: [ProfileOverview],
  'usage/leaderboard': [UsageWorkspace],
  'usage/sessions': [Sessions],
  'usage/metrics': [Metrics],
  'usage/plan-allowance': [PlanAllowance],
  'settings/access-requests': [ResetNotice, Approvals],
  'settings/password-resets': [PasswordResets],
  'settings/accounts': [Accounts],
  'settings/audit-log': [AuditLog],
  'settings/profiles': [Profiles],
  'settings/members': [Members],
  'settings/managed-keys': [ManagedKeys],
  'settings/virtual-keys': [AdminDirectKeys, VirtualKeyReviews, Broker],
  'settings/subscription-accounts': [Routing],
  'settings/routing-rules': [Routing],
  'settings/model-mapping': [Routing],
  'settings/budget': [Broker],
  'settings/model-prices': [Broker],
  'settings/session-summaries': [OpenAIApi],
  'settings/connectors': [Connectors],
  'settings/health': [Operations],
  'settings/backups': [Operations],
  'settings/diagnostics': [Operations],
  'settings/guide': [AdminGuide],
};
const preload = (page: Page) => Promise.all((views[page] ?? []).map((view) => view.preload()));
/** Downloads the other pages and charts while the browser is idle, so opening them needs only their data. The guide is large and rarely opened. */
function preloadPages() {
  const load = () => {
    for (const [id] of destinations) if (id !== 'settings/guide') void preload(id);
    void import('../shared/charts/TimeLines').catch(() => {});
  };
  if ('requestIdleCallback' in window) requestIdleCallback(load, { timeout: 4000 }); else setTimeout(load, 1500);
}

function Overview() {
  const [revision, setRevision] = useState(0);
  return (
    <>
      <ResetNotice />
      <UsageWorkspace admin />
      <div className="cu-bar">
        <button onClick={() => setRevision((value) => value + 1)}>Refresh account limits</button>
      </div>
      <AccountSummary revision={revision} />
    </>
  );
}
function SettingsNav({ page }: { page: Page }) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const current = destinations.find(([id]) => id === page)?.[1];
  const currentGroup = groups.find(([, links]) => links.some(([id]) => id === page))?.[0];
  const shown = findSettings(query);
  return (
    <aside className="side settings-side">
      <button className="section-toggle" aria-expanded={open} aria-controls="settings-nav"
        onClick={() => setOpen(!open)}>
        <span>Settings section · {current}</span><span aria-hidden="true">{open ? '▴' : '▾'}</span>
      </button>
      <nav id="settings-nav" aria-label="Settings sections" className={open ? 'open' : ''}>
        <header className="settings-nav-header">
          <strong>Settings</strong>
          <label>Find a setting<input type="search" value={query} onChange={event => setQuery(event.target.value)} placeholder="Keys, passwords, backups…" /></label>
        </header>
        <div className="settings-nav-groups">
          {!shown.length && <p className="cu-muted" role="status">No settings match. Try a different search.</p>}
          {shown.map(([name, links]) => (
            <div key={name} className="settings-nav-group" data-current={name === currentGroup || undefined}>
              <h2>{name}</h2>
              {links.map(([id, label]) => (
                <a key={id} href={link(id)} aria-current={id === page ? 'page' : undefined}
                  onClick={() => { setOpen(false); setQuery(''); }}>{label}</a>
              ))}
            </div>
          ))}
        </div>
      </nav>
    </aside>
  );
}
function Content({ page, item, user, onUser }: { page: Page; item: string; user: User; onUser: (user: User) => void }) {
  switch (page) {
    case 'overview':
      return <Overview />;
    case 'requests':
      return <RequestExplorer />;
    case 'members':
      return <MemberDirectory />;
    case 'keys':
      return <ProfileOverview item={item} />;
    case 'usage/leaderboard':
      return <UsageWorkspace admin view="leaderboard" />;
    case 'usage/sessions':
      return <Sessions />;
    case 'usage/metrics':
      return <Metrics />;
    case 'usage/plan-allowance':
      return <PlanAllowance />;
    case 'settings/access-requests':
      return (
        <>
          <ResetNotice />
          <Approvals />
        </>
      );
    case 'settings/password-resets':
      return <PasswordResets />;
    case 'settings/my-account':
      return (
        <>
          <Heading title="Your account" subtitle="Your own email and password for signing in." />
          <AccountSettings user={user} onUser={onUser} />
        </>
      );
    case 'settings/accounts':
      return <Accounts item={item} />;
    case 'settings/audit-log':
      return <AuditLog />;
    case 'settings/profiles':
      return <Profiles item={item} />;
    case 'settings/members':
      return <Members item={item} />;
    case 'settings/managed-keys':
      return <ManagedKeys item={item} />;
    case 'settings/virtual-keys':
      return (
        <>
          <Heading title="Virtual keys" />
          <AdminDirectKeys />
          <VirtualKeyReviews />
          <Broker view="keys" />
        </>
      );
    case 'settings/subscription-accounts':
      return <Routing view="accounts" item={item} />;
    case 'settings/routing-rules':
      return <Routing view="rules" />;
    case 'settings/model-mapping':
      return <Routing view="mapping" />;
    case 'settings/budget':
      return <Broker view="budget" />;
    case 'settings/model-prices':
      return <Broker view="prices" />;
    case 'settings/session-summaries':
      return <OpenAIApi />;
    case 'settings/connectors':
      return <Connectors />;
    case 'settings/claude-code':
      return <Connection setup />;
    case 'settings/health':
      return <Operations view="health" />;
    case 'settings/backups':
      return <Operations view="backups" />;
    case 'settings/diagnostics':
      return <Operations view="stream" />;
    case 'settings/gateway-status':
      return <Connection setup={false} />;
    case 'settings/guide':
      return <AdminGuide />;
  }
}
/** The portal returns an administrator to the page named after the #. */
function signInAgain() { location.replace('/' + location.hash); }
export default function AdminApp() {
  const [session, setSession] = useState<Session | null>(null),
    [authError, setAuthError] = useState(''),
    [retry, setRetry] = useState(0),
    [{ page, item }, setRoute] = useState(() => resolveRoute(location.hash));
  const section = page.split('/')[0];
  // Both navigation entries edit one routing revision. Keep the draft mounted between them.
  // Settings pages reopen for each linked item; Profiles just switches what it shows.
  const routeKey = page === 'settings/model-mapping' || page === 'settings/routing-rules' ? 'routing' : section === 'settings' ? page + '/' + item : page;
  const logout = useMutation();
  const signingOut = useRef(false);
  useEffect(() => {
    let current = true;
    const abort = new AbortController();
    setAuthError('');
    Promise.all([getSession(abort.signal), preload(resolveRoute(location.hash).page)])
      .then(([value]) => {
        if (!current) return;
        if (value.user.role === 'member') {
          location.replace('/');
          return;
        }
        setSession(value);
        preloadPages();
      })
      .catch((failure) => {
        if (!current) return;
        if (failure instanceof ApiError && (failure.status === 401 || failure.status === 403))
          signInAgain();
        else setAuthError(failure instanceof Error ? failure.message : 'Could not check your session.');
      });
    return () => {
      current = false;
      abort.abort();
    };
  }, [retry]);
  useEffect(() => {
    const expired = () => {
      setSession(null);
      if (signingOut.current) location.replace('/'); else signInAgain();
    };
    const navigate = () => {
      if (keepKeysMounted()) return;
      const route = resolveRoute(location.hash), next = route.page, hash = link(next, route.item);
      if (next !== 'usage/plan-allowance' && new URLSearchParams(location.search).has('account')) {
        const url = new URL(location.href);
        url.searchParams.delete('account');
        history.replaceState(history.state, '', url);
      }
      if (location.hash && location.hash !== hash) history.replaceState(history.state, '', hash);
      setRoute(route);
    };
    navigate();
    addEventListener('vimal-code:session-expired', expired);
    addEventListener('hashchange', navigate);
    addEventListener('popstate', navigate);
    return () => {
      removeEventListener('vimal-code:session-expired', expired);
      removeEventListener('hashchange', navigate);
      removeEventListener('popstate', navigate);
    };
  }, []);
  useEffect(() => {
    document.title = destinations.find(([id]) => id === page)?.[1] + ' · vimal-code';
    document.getElementById('admin-content')?.focus({ preventScroll: true });
    window.scrollTo(0, 0);
  }, [page]);
  return (
    <div className="cu-admin">
      <Header
        username={session?.user.username}
        destinations={destinations}
        settings={link('settings/my-account')}
        busy={logout.busy}
        logout={async () => {
          signingOut.current = true;
          try {
            await logout.run('/portal/api/logout', 'POST', {});
            setSession(null);
            location.replace('/');
          } catch {
            signingOut.current = false; // The error is shown below.
          }
        }}
      >
        {session && <Tabs label="Admin navigation" items={tabs} current={section} />}
      </Header>
      {!session ? (
        <main id="admin-content" className="cu-auth-state" tabIndex={-1}>
          <Notice error>{authError}</Notice>
          {authError ? (
            <div className="cu-bar">
              <button onClick={() => setRetry((value) => value + 1)}>Retry session check</button>
            </div>
          ) : (
            <Loading />
          )}
        </main>
      ) : (
        <>
          <main id="admin-content" className="page" tabIndex={-1}>
            <Notice error>{logout.error}</Notice>
            {session.user.role === 'viewer' && <Notice>View only. This account can open pages but can’t change anything or read prompts.</Notice>}
            {page !== 'settings/my-account' && <EmailReminder user={session.user} href={link('settings/my-account')} />}
            {section === 'usage' && <Tabs label="Usage views" items={usage} current={page} />}
            <div className={section === 'settings' ? 'with-side' : undefined}>
              {section === 'settings' && <SettingsNav key={page} page={page} />}
              <div>
                <RouteErrorBoundary key={routeKey}>
                  <Suspense fallback={<Loading />}>
                    <Content page={page} item={item} user={session.user} onUser={(user) => setSession((current) => current && { ...current, user })} />
                  </Suspense>
                </RouteErrorBoundary>
              </div>
            </div>
          </main>
        </>
      )}
    </div>
  );
}

function Connection({ setup }: { setup: boolean }) {
  const status = useResource<Row>('/admin/status'),
    members = useResource<Row[]>('/admin/members');
  const base = location.origin + (location.protocol === 'https:' ? '/gateway' : '');
  const data = status.data;
  return (
    <>
      <Heading title={setup ? 'Claude Code setup' : 'Gateway status'}>
        <button disabled={status.loading} onClick={status.refresh}>
          Refresh status
        </button>
      </Heading>
      <Notice error>{status.error || members.error}</Notice>
      {members.data && !members.data.some((member) => member.active) && (
        <Notice>
          No active member keys. <a href="#/settings/members">Create a member key</a> to send requests through the gateway.
        </Notice>
      )}
      {setup ? (
        <Panel title="Claude Code settings">
          <ConnectionSetup gateway={base} />
          <details>
            <summary>Temporary setup · this terminal only</summary>
            <pre>
              {'export ANTHROPIC_BASE_URL="' +
                base +
                '"\nexport ANTHROPIC_AUTH_TOKEN="<your-member-key>"\nexport CLAUDE_CODE_AUTO_COMPACT_WINDOW=800000\nunset ANTHROPIC_API_KEY\nclaude'}
            </pre>
            <p className="cu-muted">
              Use the member’s platform key. The upstream credential stays on the server. Captured inputs, outputs,
              and tool events are available to the administrator, subject to capture limits and retention.
            </p>
          </details>
        </Panel>
      ) : (
        <Panel title="Gateway status">
          {status.loading ? (
            <Loading />
          ) : data ? (
            <>
              <dl className="cu-coverage">
                <div>
                  <dt>Subscription compatibility</dt>
                  <dd>{text(data.subscriptionCompatibility)}</dd>
                </div>
                <div>
                  <dt>Upstream credential configured</dt>
                  <dd>{data.credentialConfigured ? 'Yes' : 'No'}</dd>
                </div>
                <div>
                  <dt>Audit readiness</dt>
                  <dd>{data.auditReady ? 'Ready' : 'Not ready'}</dd>
                </div>
                <div>
                  <dt>Capture policy</dt>
                  <dd>{text(data.capturePolicy)}</dd>
                </div>
                <div>
                  <dt>Detail retention</dt>
                  <dd>
                    {data.detailRetentionDays === 0
                      ? 'Kept indefinitely'
                      : `${text(data.detailRetentionDays)} days`}
                  </dd>
                </div>
                <div>
                  <dt>Runtime</dt>
                  <dd>
                    Java {text(data.runtime)} · {text(data.thread)} threads
                  </dd>
                </div>
              </dl>
              <details>
                <summary>All status metadata</summary>
                <pre>{pretty(data)}</pre>
              </details>
            </>
          ) : (
            <p className="cu-muted">Gateway status is unavailable. Refresh to try again.</p>
          )}
        </Panel>
      )}
    </>
  );
}
