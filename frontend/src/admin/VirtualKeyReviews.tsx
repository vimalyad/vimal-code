import { useId, useState } from 'react';
import type { FormEvent } from 'react';
import type { Price } from './Broker';
import { DIRECT_KEY_DEFAULTS, DIRECT_KEY_LIMITS, EMBEDDING_MODELS } from './keyDefaults';
import { latestModels, limitProblems } from './modelCatalog';
import { Blocked, ModelPicker } from './ModelPicker';
import { Drawer } from './parts';
import { Confirm, date, exact, Loading, money, Notice, Panel, Segments, Table, useMutation, useResource } from './ui';

type State = 'pending' | 'approved_awaiting_provisioning' | 'active' | 'revoked' | 'rejected';
type Review = { username: string; displayName: string; request: { id: string; reason: string; requestedAt: string; decidedAt: string | null }; limits: StoredLimits | null };
type Limits = { weeklyBudgetUsd: number; rpm: number; allowedModels: string[]; maxOutputTokens: number };
/** A key edited as a broker key may be missing its budget or rate. */
type StoredLimits = Omit<Limits, 'weeklyBudgetUsd' | 'rpm'> & { weeklyBudgetUsd: number | null; rpm: number | null };
const path = '/admin/virtual-key-requests';
const states: { value: State; label: string }[] = [
  { value: 'pending', label: 'Pending' },
  { value: 'approved_awaiting_provisioning', label: 'Approved' },
  { value: 'active', label: 'Active' },
  { value: 'revoked', label: 'Revoked' },
  { value: 'rejected', label: 'Rejected' },
];
const stateDescriptions: Record<State, string> = {
  pending: 'No requests are waiting for review. Members ask for a key from Developer API in their portal.',
  approved_awaiting_provisioning: 'No approved requests are waiting for a key.',
  active: 'No active direct keys. Provision a pending or approved request to create one.',
  revoked: 'No revoked keys.',
  rejected: 'No rejected requests.',
};

export default function VirtualKeyReviews() {
  const [state, setState] = useState<State>('pending');
  const review = useResource<Review[]>(`${path}?state=${state}`);
  const mutation = useMutation();
  const [notice, setNotice] = useState('');
  const [provisioning, setProvisioning] = useState<Review | null>(null);
  const [editing, setEditing] = useState<Review | null>(null);
  const [revoking, setRevoking] = useState<Review | null>(null);

  function clearFeedback() {
    mutation.clearError();
    setNotice('');
  }

  async function act(id: string, action: 'provision' | 'limits' | 'decision' | 'revoke', body: Limits | { approve: false } | Record<string, never>, message: string) {
    setNotice('');
    try {
      await mutation.run(`${path}/${encodeURIComponent(id)}/${action}`, 'POST', body);
      setNotice(message);
      review.refresh();
      return true;
    } catch { return false; /* useMutation exposes the error */ }
  }

  const rows = review.data ?? [];
  const pending = state === 'pending';
  const canProvision = pending || state === 'approved_awaiting_provisioning';
  return <Panel title="Direct OpenAI virtual key requests">
    <p>Members must already have active Claude Code access before you can provision a direct API key. The member can reveal the key in their portal once it is active.</p>
    <div className="cu-bar vk-states">
      <Segments label="Request status" values={states} value={state} onChange={value => {
        if (!mutation.busy && value !== state) { clearFeedback(); setProvisioning(null); setEditing(null); setState(value); }
      }} />
      <button type="button" disabled={review.loading || mutation.busy} onClick={() => { clearFeedback(); setProvisioning(null); setEditing(null); review.refresh(); }}>Refresh requests</button>
    </div>
    <Notice>{notice}</Notice>
    <Notice error>{review.error || mutation.error}</Notice>
    {provisioning && <LimitsForm key={provisioning.request.id} title={`Provision key for @${provisioning.username}`} action="Provision key" working="Provisioning…" stored={null} busy={mutation.busy} error={mutation.error}
      onCancel={() => { clearFeedback(); setProvisioning(null); }} onSubmit={async limits => {
        if (await act(provisioning.request.id, 'provision', limits, `Key provisioned for @${provisioning.username}.`)) setProvisioning(null);
      }} />}
    {editing && <LimitsForm key={editing.request.id} title={`Edit limits for @${editing.username}`} action="Save limits" working="Saving…" stored={editing.limits} busy={mutation.busy} error={mutation.error}
      onCancel={() => { clearFeedback(); setEditing(null); }} onSubmit={async limits => {
        if (await act(editing.request.id, 'limits', limits, `Limits saved for @${editing.username}. The key itself has not changed.`)) setEditing(null);
      }} />}
    {review.loading ? <Loading /> : !review.error && (rows.length === 0 ? <p className="cu-empty">{stateDescriptions[state]}</p> : <>
      {rows.length === 50 && <p className="cu-muted">{pending ? 'Showing the oldest 50 pending requests. More requests may appear after review.' : 'Showing up to 50 most recently decided requests in this state.'}</p>}
      <Table label="Direct OpenAI virtual key requests" headings={['Account', 'Requested', 'Use case', ...(pending ? [] : ['Decided']), ...(state === 'active' ? ['Limits', 'Allowed models'] : []), ...(canProvision || state === 'active' ? ['Actions'] : [])]}>
        {rows.map(row => <tr key={row.request.id}>
          <th scope="row">{row.displayName} (@{row.username})</th>
          <td>{date(row.request.requestedAt)}</td>
          <td>{row.request.reason}</td>
          {!pending && <td>{date(row.request.decidedAt)}</td>}
          {state === 'active' && <><td>{row.limits ? <LimitsSummary limits={row.limits} /> : '—'}</td><td>{row.limits ? <ModelNames models={row.limits.allowedModels} /> : '—'}</td></>}
          {canProvision && <td><div className="cu-bar">
            <button type="button" disabled={mutation.busy} aria-label={`Provision key: @${row.username}`} onClick={() => { clearFeedback(); setProvisioning(row); }}>Provision key</button>
            {pending && <button type="button" disabled={mutation.busy || provisioning !== null} aria-label={`Reject request: @${row.username}`} onClick={() => void act(row.request.id, 'decision', { approve: false }, 'Request rejected.')}>Reject</button>}
          </div></td>}
          {state === 'active' && <td><div className="cu-bar"><button type="button" disabled={mutation.busy || !row.limits} aria-label={`Edit limits: @${row.username}`} onClick={() => { clearFeedback(); setEditing(row); }}>Edit limits</button><button type="button" className="cu-danger" disabled={mutation.busy} aria-label={`Revoke key: @${row.username}`} onClick={() => { clearFeedback(); setRevoking(row); }}>Revoke key</button></div></td>}
        </tr>)}
      </Table>
    </>)}
    {revoking && <Confirm title={`Revoke @${revoking.username}’s key?`} description="The member will no longer be able to use this key for direct API calls. Their Claude Code access is unaffected." busy={mutation.busy}
      onClose={() => setRevoking(null)} onConfirm={async () => {
        await act(revoking.request.id, 'revoke', {}, `Key revoked for @${revoking.username}.`);
        setRevoking(null);
      }} />}
  </Panel>;
}

export function LimitsSummary({ limits }: { limits: StoredLimits }) {
  return <>{limits.weeklyBudgetUsd == null ? 'No budget' : money(limits.weeklyBudgetUsd) + ' a week'}<br />
    {limits.rpm == null ? 'No rate limit' : exact(limits.rpm) + ' requests a minute'}<br />
    <span className="cu-muted">up to {exact(limits.maxOutputTokens)} output tokens</span></>;
}
export function ModelNames({ models }: { models: string[] }) {
  const [all, setAll] = useState(false);
  if (!models.length) return <>None</>;
  return <>{(all ? models : models.slice(0, 4)).join(', ')}{models.length > 4 && <> <button type="button" className="cu-link" aria-expanded={all} onClick={() => setAll(!all)}>{all ? 'Show less' : `and ${models.length - 4} more`}</button></>}</>;
}

/** New keys start from keyDefaults and the latest models; an existing key starts from exactly what it has now. */
export function LimitsForm({ title, action, working, stored, busy, error, onSubmit, onCancel, extra, invalid = false, requireEmbeddingSelection = false }: { title: string; action: string; working: string; stored: StoredLimits | null; busy: boolean; error: string; onSubmit: (limits: Limits) => Promise<void>; onCancel: () => void; extra?: import('react').ReactNode; invalid?: boolean; requireEmbeddingSelection?: boolean }) {
  const id = useId(), broker = useResource<{ prices: Price[] }>('/admin/broker/state');
  const start = stored ?? DIRECT_KEY_DEFAULTS;
  const [budget, setBudget] = useState(String(start.weeklyBudgetUsd ?? ''));
  const [rpm, setRpm] = useState(String(start.rpm ?? ''));
  const [maxOutput, setMaxOutput] = useState(String(start.maxOutputTokens));
  const [chosen, setChosen] = useState<string[] | null>(stored?.allowedModels ?? null);
  const [typed, setTyped] = useState(stored?.allowedModels.join(', ') ?? '');
  const prices = broker.data?.prices ?? [], priced = prices.length > 0;
  const models = priced ? chosen ?? latestModels(prices.map(price => price.model)) : [...new Set(typed.split(',').map(model => model.trim()).filter(Boolean))];
  const problems = broker.loading && !broker.data ? [] : limitProblems({ budget, rpm, maxOutput, models },
    priced ? [...prices, ...EMBEDDING_MODELS].map(price => price.model) : null);
  const blocked = invalid || problems.length > 0 || (broker.loading && !broker.data);
  const range = ([min, max]: readonly [number, number]) => ({ min, max });

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!blocked && !busy) void onSubmit({ weeklyBudgetUsd: Number(budget), rpm: Number(rpm), allowedModels: models, maxOutputTokens: Number(maxOutput) });
  }

  return <Drawer label={title} title={title} onClose={onCancel}><Notice error>{error}</Notice>
    <p className="cu-muted">{stored ? 'These are the key’s current limits. Saving applies them to its next call; the member keeps the same key.' : 'Filled in with the usual limits and the latest models. Adjust them for this key if needed.'}</p>
    <form noValidate onSubmit={submit}>
      {extra}
      <div className="cu-filter-grid">
        <label>Weekly budget (USD)<input autoFocus required disabled={busy} type="number" inputMode="decimal" {...range(DIRECT_KEY_LIMITS.budget)} step="0.01" value={budget} onChange={event => setBudget(event.target.value)} /></label>
        <label>Requests per minute<input required disabled={busy} type="number" {...range(DIRECT_KEY_LIMITS.rpm)} step="1" value={rpm} onChange={event => setRpm(event.target.value)} /></label>
        <label>Max output tokens per call<input required disabled={busy} type="number" {...range(DIRECT_KEY_LIMITS.maxOutputTokens)} step="1" value={maxOutput} onChange={event => setMaxOutput(event.target.value)} /></label>
      </div>
      {broker.loading && !broker.data ? <Loading /> : <>
        {broker.error && <div className="cu-notice cu-error" role="alert">Could not load model prices: {broker.error} <button type="button" className="sm" onClick={broker.refresh}>Retry</button></div>}
        {priced ? <ModelPicker direct requireEmbeddingSelection={requireEmbeddingSelection} prices={prices} values={models} onChange={setChosen} max={DIRECT_KEY_LIMITS.models} disabled={busy} />
          : <label>Allowed model IDs (comma-separated)<input required disabled={busy} value={typed} onChange={event => setTyped(event.target.value)} /></label>}
      </>}
      <Blocked id={id} problems={problems} />
      <div className="cu-bar"><button className="cu-primary" aria-describedby={id} disabled={blocked || busy}>{busy ? working : action}</button><button type="button" onClick={onCancel} disabled={busy}>Cancel</button></div>
    </form>
  </Drawer>;
}
