import { useState, type FormEvent } from 'react';
import { StatusLabel } from '../shared/design';
import { ago, Avatar } from './parts';
import { Confirm, date, figure, Heading, Loading, Notice, text, useMutation, useResource, type Row } from './ui';
import { link } from './navigation';

const accountPath = (id: unknown) => '/admin/accounts/' + encodeURIComponent(text(id));
interface Temporary { temporaryPassword: string; expiresAt: string }

/** Email and password help for one portal account. An administrator's own login is changed on Your account. */
export function AccountAccess({ account, onChanged }: { account: Row; onChanged: () => void }) {
  const email = useMutation(), reset = useMutation();
  const [value, setValue] = useState(text(account.email ?? '')), [saved, setSaved] = useState('');
  const [confirming, setConfirming] = useState(false), [issued, setIssued] = useState<Temporary | null>(null), [note, setNote] = useState('');
  const username = '@' + text(account.username), expires = account.temporary_password_expires_at;
  if (account.role === 'admin') return <><h3>Email and password</h3>
    <p className="cu-muted">{account.email ? text(account.email) + '. ' : ''}Administrators change their own email and password under <a href={link('settings/my-account')}>Your account</a>. Nobody can reset an administrator from this console.</p></>;
  async function save(event: FormEvent) {
    event.preventDefault(); setSaved('');
    try { await email.run(accountPath(account.id) + '/email', 'PUT', { email: value.trim() }); setSaved(value.trim() ? 'Email saved.' : 'Email removed. The username still works.'); onChanged(); } catch { /* shown below */ }
  }
  async function issue() {
    setIssued(null); setNote('');
    try { const result = await reset.run<Temporary>(accountPath(account.id) + '/temporary-password', 'POST', {}); if (result) setIssued(result); onChanged(); } catch { /* shown below */ }
    setConfirming(false);
  }
  async function copy(password: string) {
    try { await navigator.clipboard.writeText(password); setNote('Copied.'); } catch { setNote('Clipboard unavailable. Select the password and copy it.'); }
  }
  return <><h3>Email</h3>
    <form className="cu-form" onSubmit={save}><label>Email for signing in<input type="email" maxLength={254} autoComplete="off" autoCapitalize="none" spellCheck={false} value={value} placeholder="None" onChange={event => setValue(event.target.value)} /></label>
      <button disabled={email.busy || value.trim() === text(account.email ?? '')}>Save email</button></form>
    <Notice error>{email.error}</Notice><Notice>{saved}</Notice>
    <h3>Password</h3>
    {!issued && Boolean(expires) && <p>{Date.parse(text(expires)) > Date.now() ? <StatusLabel status="warn">Temporary password not used yet</StatusLabel> : <StatusLabel status="crit">Temporary password expired</StatusLabel>} <span className="cu-muted">{date(expires)}</span></p>}
    {issued ? <div className="cu-secret"><p>Give this to {username} privately. It is shown only once.</p><code>{issued.temporaryPassword}</code>
      <div className="cu-bar"><button onClick={() => void copy(issued.temporaryPassword)}>Copy temporary password</button><button onClick={() => { setIssued(null); setNote(''); }}>Hide</button><span role="status">{note}</span></div>
      <p className="cu-muted">It works until {date(issued.expiresAt)} and only lets them choose a new password.</p></div>
      : <p className="cu-muted">{account.disabled_at ? 'Enable this login before setting a temporary password.' : 'Use this when they can’t sign in. They choose their own password straight after.'}</p>}
    <button disabled={reset.busy || Boolean(account.disabled_at)} onClick={() => setConfirming(true)}>Set temporary password</button>
    <Notice error>{reset.error}</Notice>
    {confirming && <Confirm title={'Set a temporary password for ' + username + '?'} description="First check that the person asking is really them, for example with a call. Their current password stops working and they are signed out of the portal. Gateway keys and running Claude Code sessions keep working."
      busy={reset.busy} onClose={() => setConfirming(false)} onConfirm={() => void issue()} />}
  </>;
}
/** Loads the login linked to a gateway member. Members created here have none. */
export function MemberLogin({ memberId }: { memberId: string }) {
  const accounts = useResource<Row[]>('/admin/accounts?search=' + encodeURIComponent(memberId)), account = accounts.data?.find(row => row.member_id === memberId);
  return <><h3>Portal login</h3><Notice error>{accounts.error}</Notice>
    {account ? <><p>{text(account.display_name)} <span className="cu-muted">@{text(account.username)}{account.email ? ' · ' + text(account.email) : ''}</span></p><a className="cu-button" href={link('settings/accounts', text(account.id))}>Email, password and sessions</a></>
      : accounts.loading ? <Loading /> : <p className="cu-muted">This member has a key but no portal login.</p>}</>;
}
export function ResetNotice() {
  const resets = useResource<Row[]>('/admin/password-resets'), count = resets.data?.length ?? 0;
  return count ? <Notice>{figure(count)} {count === 1 ? 'person needs' : 'people need'} a password reset. <a href={link('settings/password-resets')}>Review requests</a></Notice> : null;
}
export function PasswordResets() {
  const resets = useResource<Row[]>('/admin/password-resets');
  return <><Heading title="Password resets" subtitle="People who used Forgot password on the sign-in page."><button onClick={resets.refresh} disabled={resets.loading}>Refresh</button></Heading><Notice error>{resets.error}</Notice>
    <Notice>Anyone can ask for a reset in someone else’s name, and emails here are not verified. Contact the person another way before you help.</Notice>
    {!resets.data ? resets.loading && <Loading /> : resets.data.length ? <div className="cu-cards">{resets.data.map(row => <ResetCard key={text(row.id)} row={row} refresh={resets.refresh} />)}</div> : <p className="cu-empty" role="status">Nobody is waiting for a password reset.</p>}</>;
}
function ResetCard({ row, refresh }: { row: Row; refresh: () => void }) {
  const dismiss = useMutation(), count = Number(row.request_count);
  return <article className="cu-item" aria-label={'Password reset for ' + text(row.display_name)}><div className="cu-person"><Avatar name={text(row.display_name)} /><div><strong>{text(row.display_name)}</strong><span className="cu-muted">@{text(row.username)}{row.email ? ' · ' + text(row.email) : ''}</span></div></div>
    <p className="cu-muted"><span title={date(row.last_requested_at)}>Asked {ago(text(row.last_requested_at)).toLowerCase()}</span>{count > 1 && <> · {figure(count)} times</>}</p>
    {row.role === 'admin' && <p>This is an administrator, so it can’t be reset here. See Reset a forgotten password in the admin guide.</p>}
    <div className="cu-bar">{row.role !== 'admin' && <a className="cu-button cu-primary" href={link('settings/accounts', text(row.account_id))}>Open account</a>}
      <button disabled={dismiss.busy} onClick={async () => { try { await dismiss.run('/admin/password-resets/' + encodeURIComponent(text(row.id)) + '/dismiss', 'POST', {}); refresh(); } catch { /* shown below */ } }}>Dismiss</button></div>
    <Notice error>{dismiss.error}</Notice></article>;
}
