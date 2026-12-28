import { useRef, useState, type FormEvent } from 'react';
import { api, type User } from './api';

/** Dashboard shortcut, with a reminder only when no email is saved. */
export function EmailReminder({ user, href }: { user: User; href: string }) {
  if (user.email?.trim()) return <div className="cu-bar" style={{ marginBottom: 16 }}>
    <a href={href}>Change email</a>
  </div>;
  return <section className="email-reminder" aria-label="Add an email to your account">
    <div><strong>Add an email to your account</strong><p>You’ll be able to sign in with your email instead of remembering your username.</p></div>
    <a href={href}>Add email</a>
  </section>;
}

/** Repeats are checked here because the server only ever receives one copy. */
export function chosenPassword(data: FormData) {
  const next = String(data.get('newPassword'));
  if (next !== data.get('repeatPassword')) throw new Error('The new passwords don’t match. Type them again.');
  return next;
}
/** `id` keeps labels unique when several password forms are on one page. */
export function NewPasswordFields({ id }: { id: string }) {
  return (
    <>
      <label htmlFor={id + '-new'}>New password</label>
      <input id={id + '-new'} name="newPassword" type="password" minLength={12} maxLength={128} autoComplete="new-password" aria-describedby={id + '-help'} required />
      <p id={id + '-help'} className="muted">
        At least 12 characters. Use a password you don’t use anywhere else.
      </p>
      <label htmlFor={id + '-repeat'}>Repeat new password</label>
      <input id={id + '-repeat'} name="repeatPassword" type="password" minLength={12} maxLength={128} autoComplete="new-password" required />
    </>
  );
}
function useForm() {
  const [busy, setBusy] = useState(false), [error, setError] = useState(''), [saved, setSaved] = useState('');
  const active = useRef(false);
  async function submit(event: FormEvent<HTMLFormElement>, work: (data: FormData) => Promise<string>) {
    event.preventDefault();
    if (active.current) return;
    const form = event.currentTarget;
    active.current = true; setBusy(true); setError(''); setSaved('');
    try {
      const message = await work(new FormData(form));
      form.reset(); setSaved(message);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : 'Could not save. Try again.');
    } finally { active.current = false; setBusy(false); }
  }
  const result = <>{error && <div className="error" role="alert">{error}</div>}{saved && <div className="notice" role="status">{saved}</div>}</>;
  return { busy, submit, result };
}
/** The signed-in person's own email and password. Members and administrators use the same form. */
export default function AccountSettings({ user, onUser }: { user: User; onUser: (user: User) => void }) {
  const email = useForm(), password = useForm();
  const username = <input type="text" name="username" autoComplete="username" value={user.username} readOnly hidden />;
  return (
    <div className="account-settings">
      <section className="card" aria-labelledby="account-email-title">
        <h2 id="account-email-title">Email</h2>
        <p className="muted">
          {user.email ? <>You can sign in with <strong>{user.email}</strong> or your username, <strong>{user.username}</strong>.</>
            : <>Add an email so you can sign in with it as well as your username, <strong>{user.username}</strong>.</>}
        </p>
        <form aria-busy={email.busy} onSubmit={(event) => void email.submit(event, async (data) => {
          onUser(await api<User>('/portal/api/account/email', { method: 'POST',
            body: JSON.stringify({ email: data.get('email'), currentPassword: data.get('currentPassword') }) }));
          return 'Email saved. You can sign in with it now.';
        })}>
          <fieldset disabled={email.busy}>
            {username}
            <label htmlFor="account-email">{user.email ? 'New email' : 'Email'}</label>
            <input id="account-email" name="email" type="email" maxLength={254} autoComplete="email" autoCapitalize="none" spellCheck={false} required />
            <label htmlFor="account-email-password">Current password</label>
            <input id="account-email-password" name="currentPassword" type="password" maxLength={128} autoComplete="current-password" required />
            <button>{email.busy ? 'Saving…' : user.email ? 'Change email' : 'Add email'}</button>
          </fieldset>
        </form>
        {email.result}
      </section>
      <section className="card" aria-labelledby="account-password-title">
        <h2 id="account-password-title">Change password</h2>
        <p className="muted">This signs you out everywhere else. Your gateway keys and running Claude Code sessions keep working.</p>
        <form aria-busy={password.busy} onSubmit={(event) => void password.submit(event, async (data) => {
          const newPassword = chosenPassword(data);
          await api('/portal/api/account/password', { method: 'POST', body: JSON.stringify({ currentPassword: data.get('currentPassword'), newPassword }) });
          return 'Password changed. Your other browsers and devices are signed out.';
        })}>
          <fieldset disabled={password.busy}>
            {username}
            <label htmlFor="account-current">Current password</label>
            <input id="account-current" name="currentPassword" type="password" maxLength={128} autoComplete="current-password" required />
            <NewPasswordFields id="account-password" />
            <button>{password.busy ? 'Saving…' : 'Change password'}</button>
          </fieldset>
        </form>
        {password.result}
      </section>
    </div>
  );
}
