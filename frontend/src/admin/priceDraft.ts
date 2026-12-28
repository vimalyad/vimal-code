export interface PriceRates {
  model: string; inputUsdPerMTok: number; cachedInputUsdPerMTok: number; outputUsdPerMTok: number;
  longContextTokens: number | null; longInputUsdPerMTok: number | null; longCachedInputUsdPerMTok: number | null; longOutputUsdPerMTok: number | null;
}
const normal = ['inputUsdPerMTok', 'cachedInputUsdPerMTok', 'outputUsdPerMTok'] as const;
export const longFields = ['longContextTokens', 'longInputUsdPerMTok', 'longCachedInputUsdPerMTok', 'longOutputUsdPerMTok'] as const;
export type PriceDraft = Record<keyof PriceRates, string>;

export function priceDraft(saved?: PriceRates): PriceDraft {
  const field = (name: keyof PriceRates) => String(saved?.[name] ?? '');
  return { model: field('model'), inputUsdPerMTok: field('inputUsdPerMTok'), cachedInputUsdPerMTok: field('cachedInputUsdPerMTok'), outputUsdPerMTok: field('outputUsdPerMTok'),
    longContextTokens: field('longContextTokens'), longInputUsdPerMTok: field('longInputUsdPerMTok'), longCachedInputUsdPerMTok: field('longCachedInputUsdPerMTok'), longOutputUsdPerMTok: field('longOutputUsdPerMTok') };
}
/** Saving would drop rates for large requests that the model has today. */
export const clearsLongRates = (draft: PriceDraft, saved?: PriceRates) => saved?.longContextTokens != null && longFields.every(field => !draft[field].trim());

const isRate = (value: string) => value.trim() !== '' && Number(value) >= 0 && Number(value) <= 1000;
/** Only suggest a cached rate on creation, and stop once the admin has edited that field. */
export function updatePriceDraft(draft: PriceDraft, name: keyof PriceDraft, value: string, suggestCachedRate: boolean): PriceDraft {
  const next = { ...draft, [name]: value };
  if (name === 'inputUsdPerMTok' && suggestCachedRate) {
    // The broker accepts up to six decimal places. Format first to avoid floating-point artifacts.
    next.cachedInputUsdPerMTok = isRate(value) ? String(Number((Number(value) * 0.1).toFixed(6))) : '';
  }
  return next;
}

export function priceProblems(draft: PriceDraft, priced: string[], saved?: PriceRates, { clearConfirmed = false, cachedConfirmed = false } = {}) {
  const problems: string[] = [], model = draft.model.trim(), long = longFields.some(field => draft[field].trim());
  if (!/^[A-Za-z0-9._:-]{1,100}$/.test(model)) problems.push('Enter the model name exactly as OpenAI writes it.');
  else if (!saved && priced.includes(model)) problems.push(`${model} already has a price. Close this and edit it instead.`);
  if (!normal.every(field => isRate(draft[field]))) problems.push('Enter the input, cached input and output rates, each from $0 to $1,000.');
  if (!saved && !cachedConfirmed) problems.push('Verify and confirm the published cached-input rate before saving.');
  if (long) {
    const tokens = Number(draft.longContextTokens);
    if (!Number.isInteger(tokens) || tokens < 1 || tokens > 10_000_000) problems.push('Enter how many input tokens make a request large, or leave all large-request fields empty.');
    if (!isRate(draft.longInputUsdPerMTok) || !isRate(draft.longOutputUsdPerMTok) || (draft.longCachedInputUsdPerMTok.trim() && !isRate(draft.longCachedInputUsdPerMTok)))
      problems.push('Enter the large-request input and output rates, each from $0 to $1,000.');
  } else if (clearsLongRates(draft, saved) && !clearConfirmed) problems.push('Confirm that large requests should be charged at the normal rates.');
  return problems;
}
/** Always names every field: null clears a long-context rate on purpose, it is never just left out. */
export function priceBody(draft: PriceDraft): PriceRates {
  const optional = (value: string) => value.trim() === '' ? null : Number(value);
  return { model: draft.model.trim(), inputUsdPerMTok: Number(draft.inputUsdPerMTok), cachedInputUsdPerMTok: Number(draft.cachedInputUsdPerMTok), outputUsdPerMTok: Number(draft.outputUsdPerMTok),
    longContextTokens: optional(draft.longContextTokens), longInputUsdPerMTok: optional(draft.longInputUsdPerMTok), longCachedInputUsdPerMTok: optional(draft.longCachedInputUsdPerMTok), longOutputUsdPerMTok: optional(draft.longOutputUsdPerMTok) };
}
