import { useId, useState } from 'react';
import { figure } from './ui';
import type { Price } from './Broker';
import { EMBEDDING_MODELS } from './keyDefaults';
import { groupModels, latestModels } from './modelCatalog';

const rate = (value: number) => '$' + Number(value);
const same = (a: string[], b: string[]) => a.length === b.length && a.every(value => b.includes(value));
type Section = { id: string; label: string; models: string[]; note?: string };

/** Models a key may call: what is chosen, as removable chips, above a searchable list with the newest first. */
export function ModelPicker({ prices, values, onChange, max, direct = false, requireEmbeddingSelection = false, disabled = false }: {
  prices: Price[]; values: string[]; onChange: (values: string[]) => void; max: number; direct?: boolean; requireEmbeddingSelection?: boolean; disabled?: boolean;
}) {
  const id = useId(), [filter, setFilter] = useState(''), [older, setOlder] = useState(false);
  const names = prices.map(price => price.model), latest = latestModels(names), query = filter.trim().toLowerCase();
  const embeddings = direct ? EMBEDDING_MODELS.filter(item => !names.includes(item.model)) : [];
  const notes = new Map<string, string>([
    ...prices.map(price => [price.model, `${rate(price.inputUsdPerMTok)} in · ${rate(price.outputUsdPerMTok)} out`] as const),
    ...embeddings.map(item => [item.model, `${rate(item.inputUsdPerMTok)} in`] as const),
  ]);
  const groups = groupModels(names);
  const sections: Section[] = [...groups.filter(group => group.id !== 'older'),
    ...(embeddings.length ? [{ id: 'embeddings', label: 'Embeddings', models: embeddings.map(item => item.model), note: requireEmbeddingSelection ? 'Select to allow embeddings on this key.' : 'Every member direct key can call these, ticked or not.' }] : []),
    ...groups.filter(group => group.id === 'older')];
  const shown = sections.map(section => ({ ...section, models: section.models.filter(model => model.toLowerCase().includes(query)) })).filter(section => section.models.length);
  const toggle = (model: string) => onChange(values.includes(model) ? values.filter(value => value !== model) : [...values, model]);
  return <fieldset className="mp" disabled={disabled}>
    <legend>Allowed models</legend>
    <div className="cu-bar mp-head"><strong className={values.length > max ? 'crit' : undefined} role="status">{figure(values.length)}/{max} selected</strong>
      <button type="button" className="cu-link" disabled={!latest.length || same(values, latest)} onClick={() => onChange(latest)}>Use latest</button>
      <button type="button" className="cu-link" disabled={!values.length} onClick={() => onChange([])}>Clear</button></div>
    {values.length > 0 && <ul className="mp-chips" aria-label="Selected models">{values.map(model => <li key={model}><span>{model}{!notes.has(model) && <em className="warn"> no price</em>}</span>
      <button type="button" aria-label={'Remove ' + model} onClick={() => toggle(model)}>✕</button></li>)}</ul>}
    <input type="search" aria-label="Search models" placeholder={`Search ${names.length + embeddings.length} models`} value={filter} onChange={event => setFilter(event.target.value)}
      onKeyDown={event => { if (event.key === 'Enter') event.preventDefault(); }} />
    <div className="mp-list">{shown.length ? shown.map(section => {
      const collapsible = section.id === 'older' && !query, open = !collapsible || older, heading = `${id}-${section.id}`;
      return <div key={section.id} role="group" aria-labelledby={heading}>
        {collapsible ? <button type="button" className="mp-group" id={heading} aria-expanded={older} onClick={() => setOlder(!older)}><span aria-hidden="true">{older ? '▾' : '▸'}</span>{section.label} ({section.models.length})</button>
          : <div className="mp-group" id={heading}>{section.label}</div>}
        {section.note && <p className="cu-muted">{section.note}</p>}
        {open && section.models.map(model => <label key={model}><input type="checkbox" checked={values.includes(model)} onChange={() => toggle(model)} /><span>{model}</span><small>{notes.get(model)}</small></label>)}
      </div>;
    }) : <p className="cu-empty">{query ? `No model matches “${filter.trim()}”.` : 'No models are priced yet. Add one under Model prices.'}</p>}</div>
    <p className="cu-muted">Prices are USD per 1M tokens. Models come from <a href="#/settings/model-prices">Model prices</a>.</p>
  </fieldset>;
}

/** Why the button beside it is disabled. */
export function Blocked({ id, problems }: { id: string; problems: string[] }) {
  return <div id={id} className="mp-blocked" role="status">{problems.map(problem => <p key={problem}>{problem}</p>)}</div>;
}
