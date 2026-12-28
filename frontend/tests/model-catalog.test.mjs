import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { compareVersions, groupModels, latestModels, limitProblems, newestFirst } from '../src/admin/modelCatalog.ts';
import { DIRECT_KEY_DEFAULTS } from '../src/admin/keyDefaults.ts';

const priced = JSON.parse(await readFile(new URL('fixtures/model-prices.json', import.meta.url), 'utf8')).map(p => p.model);

test('latest is the newest version of each family in the newest generation', () => {
  assert.deepEqual(latestModels([...priced, 'gpt-6.3-astra']), ['gpt-6.3-astra', 'gpt-6.2-sol', 'gpt-6.1-terra', 'gpt-6-luna']);
  assert.deepEqual(latestModels(priced), ['gpt-6.2-astra', 'gpt-6.2-sol', 'gpt-6.1-terra', 'gpt-6-luna']);
});

test('versions compare numerically', () => {
  assert.ok(compareVersions([6, 10], [6, 2]) > 0);
  assert.equal(compareVersions([6], [6, 0]), 0);
  assert.deepEqual(latestModels(['gpt-6.10-sol', 'gpt-6.2-sol', 'gpt-6-sol']), ['gpt-6.10-sol']);
  assert.deepEqual(latestModels(['gpt-9-sol', 'gpt-10-sol', 'gpt-9-luna']), ['gpt-10-sol']);
  assert.deepEqual(['gpt-6.2-sol', 'o3', 'gpt-6.10-sol', 'gpt-5.4-2026-03-05', 'gpt-5.4'].sort(newestFirst),
    ['gpt-6.10-sol', 'gpt-6.2-sol', 'gpt-5.4', 'gpt-5.4-2026-03-05', 'o3']);
});

test('dated snapshots and variants never become latest', () => {
  const noise = ['gpt-7-sol-2027-01-01', 'gpt-7-sol-0125', 'gpt-7', 'gpt-7-codex', 'gpt-7-mini', 'gpt-7-nano', 'gpt-7-pro', 'gpt-7-chat-latest', 'gpt-7-codex-max', 'chat-latest', 'o9'];
  assert.deepEqual(latestModels([...noise, 'gpt-6-sol']), ['gpt-6-sol']);
  assert.deepEqual(latestModels(noise), []);
  assert.deepEqual(latestModels([]), []);
});

test('groups cover every priced model once, with superseded and dated ones last', () => {
  const groups = groupModels(priced), of = id => groups.find(g => g.id === id).models;
  assert.deepEqual(groups.map(g => g.id), ['latest', 'current', 'older']);
  assert.deepEqual(groups.flatMap(g => g.models).sort(), [...priced].sort());
  assert.deepEqual(of('current').slice(0, 5), ['gpt-6.1-sol', 'gpt-6-astra', 'gpt-6-sol', 'gpt-5.5', 'gpt-5.5-pro']);
  for (const model of ['gpt-5.5', 'gpt-5.4-mini', 'gpt-5.3-codex']) assert.ok(of('current').includes(model), model);
  for (const model of ['gpt-5.6-sol', 'gpt-5', 'gpt-4o', 'o3', 'gpt-5.5-2026-04-23']) assert.ok(of('older').includes(model), model);
  assert.ok(groupModels(['brand-new-model'])[0].id === 'current');
});

test('limit problems explain every blocked save', () => {
  const good = { budget: String(DIRECT_KEY_DEFAULTS.weeklyBudgetUsd), rpm: String(DIRECT_KEY_DEFAULTS.rpm), maxOutput: String(DIRECT_KEY_DEFAULTS.maxOutputTokens), models: latestModels(priced) };
  const problems = change => limitProblems({ ...good, ...change }, priced).join(' ');
  assert.equal(problems({}), '');
  for (const budget of ['', '0', '101', '1.234', '1e1']) assert.match(problems({ budget }), /weekly budget/, budget);
  for (const rpm of ['', '0', '121', '1.5']) assert.match(problems({ rpm }), /requests per minute/);
  assert.match(problems({ maxOutput: '128001' }), /output tokens/);
  assert.match(problems({ models: [] }), /at least one/);
  assert.equal(problems({ models: priced.slice(0, 20) }), '');
  assert.match(problems({ models: priced.slice(0, 22) }), /Remove 2 models/);
  assert.match(problems({ models: ['gone-model'] }), /gone-model: no price/);
  assert.equal(limitProblems({ ...good, models: ['gone-model'] }, null).length, 0);
});
