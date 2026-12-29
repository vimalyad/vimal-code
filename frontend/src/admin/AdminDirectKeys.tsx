import { useState } from 'react';
import { Confirm, Loading, Notice, Panel, Table, useMutation, useResource } from './ui';
import { LimitsForm, LimitsSummary, ModelNames } from './VirtualKeyReviews';
import { Drawer } from './parts';

const path = '/admin/direct-api-keys';
type Key = {
  id: string; name: string; prefix: string; active: boolean;
  limits: { weeklyBudgetUsd: number; rpm: number; allowedModels: string[]; maxOutputTokens: number };
};

export default function AdminDirectKeys() {
  const keys = useResource<Key[]>(path), mutation = useMutation();
  const [creating, setCreating] = useState(false), [name, setName] = useState('');
  const [secret, setSecret] = useState<string | null>(null), [copyStatus, setCopyStatus] = useState('');
  const [revoking, setRevoking] = useState<Key | null>(null);
  const publicBase = `${location.origin}/gateway/api/v1`;
  return <Panel title="My Direct API keys · OPENAI_KEY">
    <p>Create a key for your own Admin account without a member approval request. It works on <code>{publicBase}</code> and cannot sign in to the Admin console.</p>
    <div className="cu-bar"><button type="button" className="cu-primary" disabled={mutation.busy || creating || !!secret} onClick={() => {
      mutation.clearError(); setName(''); setCreating(true);
    }}>Create OPENAI_KEY</button></div>
    <Notice error>{keys.error || (!creating && !revoking ? mutation.error : '')}</Notice>
    {keys.loading ? <Loading /> : !keys.error && <Table label="My Direct API keys" headings={['Key', 'Status', 'Limits', 'Allowed models', 'Actions']} empty={!keys.data?.length}>
      {keys.data?.map(key => <tr key={key.id}><th scope="row">{key.name}<br /><code>{key.prefix}…</code></th>
        <td>{key.active ? 'Active' : 'Revoked'}</td><td><LimitsSummary limits={key.limits} /></td><td><ModelNames models={key.limits.allowedModels} /></td>
        <td>{key.active && <button type="button" disabled={mutation.busy || creating || !!secret} onClick={() => { mutation.clearError(); setRevoking(key); }}>Revoke key</button>}</td></tr>)}
    </Table>}
    {creating && <LimitsForm title="Create OPENAI_KEY" action="Create key" working="Creating…" stored={null} busy={mutation.busy} error={mutation.error}
      extra={<label>Key name<input maxLength={100} required disabled={mutation.busy} value={name} onChange={event => setName(event.target.value)} placeholder="Weekly reports" /></label>}
      requireEmbeddingSelection invalid={!name.trim()} onCancel={() => { if (!mutation.busy) setCreating(false); }}
      onSubmit={async limits => {
        try {
          const result = await mutation.run<{ key: string }>(path, 'POST', { name: name.trim(), ...limits });
          if (result?.key) { setCreating(false); setCopyStatus(''); setSecret(result.key); keys.refresh(); }
        } catch { /* Error shown in the form. */ }
      }} />}
    {secret && <Drawer label="Your new OPENAI_KEY" title="Your new OPENAI_KEY" onClose={() => setSecret(null)}>
      <div className="cu-secret"><p>Copy this key now. It won’t be shown again.</p><code>{secret}</code>
        <div className="cu-bar"><button type="button" onClick={async () => {
          try { await navigator.clipboard.writeText(secret); setCopyStatus('Key copied.'); }
          catch { setCopyStatus('Clipboard unavailable. Select and copy the key directly.'); }
        }}>Copy key</button><button type="button" onClick={() => setSecret(null)}>Done</button></div><Notice>{copyStatus}</Notice></div>
      <p>Use it as a Bearer token with <code>{publicBase}</code>. To test without sending a prompt, call <code>GET /models</code>.</p>
    </Drawer>}
    {revoking && <Confirm title={`Revoke ${revoking.name}?`} description="This stops the key from making public API calls. Your Admin sign-in and other keys are unaffected." busy={mutation.busy}
      onClose={() => setRevoking(null)} onConfirm={async () => {
        try { await mutation.run(`${path}/${encodeURIComponent(revoking.id)}/revoke`, 'POST', {}); setRevoking(null); keys.refresh(); }
        catch { setRevoking(null); }
      }} />}
  </Panel>;
}
