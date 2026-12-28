import { DIRECT_KEY_LIMITS } from './keyDefaults.ts';

const dated = /-(\d{4}-\d{2}-\d{2}|\d{8}|\d{4})$/;
/** Variants that are not a main model family of their own. */
const variants = new Set(['o', 'codex', 'mini', 'nano', 'pro', 'max', 'turbo', 'latest', 'preview', 'audio', 'realtime', 'search', 'transcribe', 'tts']);

/** gpt-6.2-sol → version [6, 2], family "sol"; gpt-4o-mini → [4], "o-mini". Null for names that are not gpt-<version>[-<family>]. */
function parse(model: string) {
  const match = /^gpt-(\d+(?:\.\d+)*)(o)?(?:-(.+))?$/.exec(model.replace(dated, ''));
  return match ? { version: match[1]!.split('.').map(Number), family: [match[2], match[3]].filter(Boolean).join('-') } : null;
}
/** Numeric, so 6.10 is newer than 6.2 and 6 equals 6.0. */
export function compareVersions(a: number[], b: number[]) {
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const difference = (a[i] ?? 0) - (b[i] ?? 0);
    if (difference) return difference;
  }
  return 0;
}
/** Newest first. Names without a gpt version follow, highest number first; a dated snapshot follows its own model. */
export function newestFirst(a: string, b: string) {
  const left = parse(a), right = parse(b);
  if (!left || !right) return left ? -1 : right ? 1 : b.localeCompare(a, 'en', { numeric: true });
  return compareVersions(right.version, left.version) || left.family.localeCompare(right.family)
    || Number(dated.test(a)) - Number(dated.test(b)) || b.localeCompare(a);
}
function newestPerFamily(models: string[]) {
  const newest = new Map<string, string>();
  for (const model of [...models].sort(newestFirst)) {
    const family = parse(model)!.family;
    if (!newest.has(family)) newest.set(family, model);
  }
  return [...newest.values()];
}
const major = (model: string) => parse(model)?.version[0] ?? 0;

/** The newest version of each main family in the newest generation, worked out from the priced names. */
export function latestModels(models: string[]) {
  const main = models.filter(model => !dated.test(model) && /^[a-z]+$/.test(parse(model)?.family ?? '') && !variants.has(parse(model)!.family));
  const generation = Math.max(0, ...main.map(major));
  return newestPerFamily(main.filter(model => major(model) === generation));
}

export type ModelGroup = { id: 'latest' | 'current' | 'older'; label: string; models: string[] };
/**
 * Current: the rest of the newest generation, the newest of each variant one generation back, and names we cannot place.
 * Older: everything superseded, dated snapshots and the o-series.
 */
export function groupModels(models: string[]): ModelGroup[] {
  const latest = latestModels(models), undated = models.filter(model => !dated.test(model));
  const generation = Math.max(0, ...latest.map(major)) || Math.max(0, ...undated.map(major));
  const previous = newestPerFamily(undated.filter(model => parse(model))).filter(model => major(model) === generation - 1);
  const current = undated.filter(model => !latest.includes(model)
    && (parse(model) ? major(model) >= generation || previous.includes(model) : !/^o\d/.test(model)));
  const groups: ModelGroup[] = [
    { id: 'latest', label: 'Latest', models: latest },
    { id: 'current', label: 'Other current', models: current },
    { id: 'older', label: 'Older and dated versions', models: models.filter(model => !latest.includes(model) && !current.includes(model)) },
  ];
  for (const group of groups) group.models.sort(newestFirst);
  return groups.filter(group => group.models.length);
}

export type LimitsInput = { budget: string; rpm: string; maxOutput: string; models: string[] };
const outside = (value: string, [min, max]: readonly [number, number], whole: boolean) =>
  value.trim() === '' || !Number.isFinite(Number(value)) || Number(value) < min || Number(value) > max || (whole && !Number.isInteger(Number(value)));

/** Every reason a direct key cannot be saved, in form order. `callable` null means the prices are not known. */
export function limitProblems({ budget, rpm, maxOutput, models }: LimitsInput, callable: string[] | null) {
  const { budget: money, rpm: rate, maxOutputTokens: output, models: most } = DIRECT_KEY_LIMITS, problems: string[] = [];
  if (outside(budget, money, false) || !/^\d*\.?\d{0,2}$/.test(budget.trim())) problems.push(`Enter a weekly budget from $${money[0]} to $${money[1]}, in whole cents.`);
  if (outside(rpm, rate, true)) problems.push(`Enter ${rate[0]} to ${rate[1]} requests per minute.`);
  if (outside(maxOutput, output, true)) problems.push(`Enter ${output[0]} to ${output[1].toLocaleString('en')} output tokens per call.`);
  return [...problems, ...modelProblems(models, most, callable)];
}
export function modelProblems(models: string[], most: number, callable: string[] | null = null) {
  const problems: string[] = [];
  if (!models.length) problems.push('Choose at least one model.');
  if (models.length > most) problems.push(`Remove ${models.length - most} model${models.length - most === 1 ? '' : 's'}: a key can have at most ${most}.`);
  const invalid = models.filter(model => !/^[A-Za-z0-9._:-]{1,100}$/.test(model));
  if (invalid.length) problems.push(`Not a valid model name: ${invalid.join(', ')}.`);
  const unpriced = callable ? models.filter(model => !invalid.includes(model) && !callable.includes(model)) : [];
  if (unpriced.length) problems.push(`Remove ${unpriced.join(', ')}: no price is set, so it cannot be called.`);
  return problems;
}
