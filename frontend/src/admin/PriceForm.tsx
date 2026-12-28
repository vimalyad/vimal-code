import { useId, useState } from 'react';
import { Blocked } from './ModelPicker';
import { Drawer } from './parts';
import { clearsLongRates, priceBody, priceDraft, priceProblems, updatePriceDraft } from './priceDraft';
import type { PriceDraft, PriceRates } from './priceDraft';
import { Notice } from './ui';

export function PriceForm({ saved, priced, busy, error, onSubmit, onCancel }: { saved?: PriceRates; priced: string[]; busy: boolean; error: string; onSubmit: (price: PriceRates) => void; onCancel: () => void }) {
  const id = useId(), [draft, setDraft] = useState(() => priceDraft(saved)), [confirmed, setConfirmed] = useState(false);
  const [cachedEdited, setCachedEdited] = useState(false), [cachedConfirmed, setCachedConfirmed] = useState(false);
  const problems = priceProblems(draft, priced, saved, { clearConfirmed: confirmed, cachedConfirmed }), title = saved ? 'Edit ' + saved.model : 'Add model price';
  const field = (name: keyof PriceDraft, label: string, props: Record<string, unknown> = { min: 0, max: 1000, step: '0.000001' }) =>
    <label>{label}<input type="number" disabled={busy} {...props} value={draft[name]} onChange={event => {
      setConfirmed(false);
      if (name === 'cachedInputUsdPerMTok') setCachedEdited(true);
      if (name === 'model' || name === 'inputUsdPerMTok' || name === 'cachedInputUsdPerMTok') setCachedConfirmed(false);
      setDraft(updatePriceDraft(draft, name, event.target.value, !saved && !cachedEdited));
    }} /></label>;
  return <Drawer label="Model price" title={title} onClose={onCancel}><Notice error>{error}</Notice>
    <form noValidate onSubmit={event => { event.preventDefault(); if (!problems.length && !busy) onSubmit(priceBody(draft)); }}>
      <p className="cu-muted">All rates are USD per 1M tokens.</p>
      <div className="cu-filter-grid">
        {!saved && field('model', 'Model name', { type: 'text', autoFocus: true, maxLength: 100, placeholder: 'gpt-6-luna' })}
        {field('inputUsdPerMTok', 'Input')}{field('cachedInputUsdPerMTok', 'Cached input')}{field('outputUsdPerMTok', 'Output')}
      </div>
      {!saved && <>
        <p className="cu-muted">The cached-input rate starts at 10% of the input rate as a suggestion only. Edit it to match OpenAI’s published rate.</p>
        <label className="bk-rate-check"><input type="checkbox" checked={cachedConfirmed} disabled={busy || draft.cachedInputUsdPerMTok.trim() === ''}
          onChange={event => setCachedConfirmed(event.target.checked)} />I’ve checked that the cached-input rate matches OpenAI’s published rate for this model.</label>
      </>}
      <h3>Large requests</h3>
      <p className="cu-muted">For models that cost more above a certain input size. Leave all four empty if this model has one price. An empty cached rate uses the normal one.</p>
      <div className="cu-filter-grid">
        {field('longContextTokens', 'Applies above (input tokens)', { min: 1, max: 10_000_000, step: 1 })}
        {field('longInputUsdPerMTok', 'Large input')}{field('longCachedInputUsdPerMTok', 'Large cached input')}{field('longOutputUsdPerMTok', 'Large output')}
      </div>
      {clearsLongRates(draft, saved) && <div className="cu-notice"><label><input type="checkbox" checked={confirmed} onChange={event => setConfirmed(event.target.checked)} /> Remove the large-request rates and charge every request at the normal rates</label></div>}
      <Blocked id={id} problems={problems} />
      <div className="cu-bar"><button className="cu-primary" aria-describedby={id} disabled={busy || problems.length > 0}>{busy ? 'Saving…' : 'Save price'}</button><button type="button" disabled={busy} onClick={onCancel}>Cancel</button></div>
    </form></Drawer>;
}
