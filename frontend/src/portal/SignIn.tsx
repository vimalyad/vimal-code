import { useState, type FormEvent } from 'react';
import { api, setCsrf, type Session } from '../shared/api';
import { chosenPassword, NewPasswordFields } from '../shared/AccountSettings';
import { suggestUsername } from './usernameSuggestion';

type Step = 'login' | 'register' | 'forgot' | 'requested' | 'choose';
const text: Record<Step, [title: string, help: string]> = {
  login: ['Welcome back', 'Sign in to manage your token and usage.'],
  register: ['Create your account', 'Gateway access is approved separately.'],
  forgot: ['Forgot your password?', 'Your administrator resets passwords. Enter your username or email to let them know.'],
  requested: ['Ask your administrator', 'If that account exists, your administrator can now see your request.'],
  choose: ['Choose a new password', 'You signed in with a temporary password. Choose your own password to continue.'],
};
/** Sign in, registration, and both sides of a password reset. No email is sent at any point. */
export default function SignIn({ busy, error, action, clearError, onSession }: {
  busy: boolean;
  error: string;
  action: (work: () => Promise<void>) => Promise<void>;
  clearError: () => void;
  onSession: (session: Session) => Promise<void>;
}) {
  const [step, setStep] = useState<Step>('login'), [username, setUsername] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [registrationUsername, setRegistrationUsername] = useState<string>();
  const suggested = suggestUsername(displayName);
  function go(next: Step) {
    if (step === 'choose') setCsrf('');
    if (next === 'register' && step !== next) { setDisplayName(''); setRegistrationUsername(undefined); }
    setStep(next);
    clearError();
  }
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget, data = new FormData(form);
    const send = <T,>(path: string, body: object) => api<T>(path, { method: 'POST', body: JSON.stringify(body) });
    await action(async () => {
      if (step === 'forgot') {
        await send('/portal/api/password/forgot', { username: data.get('username') });
        go('requested');
        return;
      }
      const credentials = { username: data.get('username'), password: data.get('password') };
      const session = step === 'choose' ? await send<Session>('/portal/api/password/complete', { newPassword: chosenPassword(data) })
        : step === 'register' ? await send<Session>('/portal/api/register', { ...credentials, email: data.get('email'), displayName: data.get('displayName') })
          : await send<Session>('/portal/api/login', credentials);
      form.reset();
      if (session.passwordChangeRequired) {
        setCsrf(session.csrfToken);
        setUsername(session.user.username);
        setStep('choose');
      } else await onSession(session);
    });
  }
  const [title, help] = text[step];
  const back = <button type="button" className="cu-link" disabled={busy} onClick={() => go('login')}>Back to sign in</button>;
  return (
    <section className="card auth-card" aria-labelledby="auth-title">
      {(step === 'login' || step === 'register') && (
        <div className="tabs" role="group" aria-label="Account access">
          {(['login', 'register'] as const).map((value) => (
            <button type="button" key={value} disabled={busy} aria-pressed={value === step} onClick={() => go(value)}>
              {value === 'register' ? 'Create account' : 'Sign in'}
            </button>
          ))}
        </div>
      )}
      <h2 id="auth-title">{title}</h2>
      <p className="muted" role={step === 'requested' ? 'status' : undefined}>{help}</p>
      {error && <div className="error" role="alert">{error}</div>}
      {step === 'requested' ? (
        <>
          <p>Contact them directly too. They will check it’s you, then give you a temporary password to sign in with.</p>
          {back}
        </>
      ) : (
        <form key={step} onSubmit={submit} aria-busy={busy}>
          <fieldset disabled={busy}>
            {step === 'register' && (
              <>
                <label htmlFor="displayName">Your name</label>
                <input id="displayName" name="displayName" maxLength={55} autoComplete="name" value={displayName} onChange={event => setDisplayName(event.target.value)} required />
                <label htmlFor="username">Username</label>
                <input id="username" name="username" minLength={3} maxLength={40} value={registrationUsername ?? suggested}
                  onChange={event => setRegistrationUsername(event.target.value)} aria-describedby="username-help" pattern="[A-Za-z0-9][A-Za-z0-9_.\-]{2,39}"
                  title="3 to 40 letters, numbers, dots, dashes or underscores" autoComplete="username" autoCapitalize="none" spellCheck={false} required />
                <p id="username-help" className="muted">We suggest a username based on your name. You can change it before signing up.</p>
                <label htmlFor="email">Email</label>
                <input id="email" name="email" type="email" maxLength={254} autoComplete="email" autoCapitalize="none" spellCheck={false}
                  aria-describedby="email-help" required />
                <p id="email-help" className="muted">You can sign in with your email or your username.</p>
              </>
            )}
            {(step === 'login' || step === 'forgot') && (
              <>
                <label htmlFor="username">Username or email</label>
                <input id="username" name="username" maxLength={254} autoComplete="username" autoCapitalize="none" spellCheck={false} required />
              </>
            )}
            {(step === 'login' || step === 'register') && (
              <>
                <label htmlFor="password">Password</label>
                <input id="password" name="password" type="password" minLength={step === 'register' ? 12 : 1} maxLength={128}
                  autoComplete={step === 'register' ? 'new-password' : 'current-password'} aria-describedby={step === 'register' ? 'password-help' : undefined} required />
                {step === 'register' && <p id="password-help" className="muted">At least 12 characters. Use a password for this platform.</p>}
              </>
            )}
            {step === 'choose' && (
              <>
                <label htmlFor="username">Account</label>
                <input id="username" name="username" autoComplete="username" value={username} readOnly />
                <NewPasswordFields id="reset" />
              </>
            )}
            <button className="wide">
              {busy ? 'Loading…' : { login: 'Sign in', register: 'Create account', forgot: 'Request a reset', choose: 'Save and continue' }[step]}
            </button>
          </fieldset>
          {step === 'login' && <button type="button" className="cu-link" disabled={busy} onClick={() => go('forgot')}>Forgot password?</button>}
          {(step === 'forgot' || step === 'choose') && back}
        </form>
      )}
    </section>
  );
}
