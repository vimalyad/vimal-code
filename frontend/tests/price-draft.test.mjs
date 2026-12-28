import test from 'node:test';
import assert from 'node:assert/strict';
import { priceBody, priceDraft, priceProblems, updatePriceDraft } from '../src/admin/priceDraft.ts';

const saved = { model: 'gpt-5.4', inputUsdPerMTok: 2.5, cachedInputUsdPerMTok: 0.25, outputUsdPerMTok: 15, longContextTokens: 272000, longInputUsdPerMTok: 5, longCachedInputUsdPerMTok: 0.5, longOutputUsdPerMTok: 22.5 };
const none = { longContextTokens: '', longInputUsdPerMTok: '', longCachedInputUsdPerMTok: '', longOutputUsdPerMTok: '' };

test('editing one rate keeps every long-context rate', () => {
  const draft = { ...priceDraft(saved), inputUsdPerMTok: '3' };
  assert.deepEqual(priceProblems(draft, [saved.model], saved), []);
  assert.deepEqual(priceBody(draft), { ...saved, inputUsdPerMTok: 3 });
});
test('clearing the long-context rates needs confirmation and sends explicit nulls', () => {
  const draft = { ...priceDraft(saved), ...none };
  assert.match(priceProblems(draft, [], saved).join(), /Confirm/);
  assert.deepEqual(priceProblems(draft, [], saved, { clearConfirmed: true }), []);
  assert.deepEqual(priceBody(draft), { ...saved, longContextTokens: null, longInputUsdPerMTok: null, longCachedInputUsdPerMTok: null, longOutputUsdPerMTok: null });
});
test('incomplete prices and accidental overwrites are refused', () => {
  const draft = priceDraft(saved);
  assert.match(priceProblems({ ...draft, longOutputUsdPerMTok: '' }, [], saved).join(), /large-request input and output/);
  assert.match(priceProblems({ ...draft, longContextTokens: '' }, [], saved).join(), /how many input tokens/);
  assert.match(priceProblems({ ...draft, outputUsdPerMTok: '' }, [], saved).join(), /cached input and output rates/);
  assert.match(priceProblems(draft, ['gpt-5.4']).join(), /already has a price/);
  assert.equal(priceProblems({ ...draft, ...none }, [], undefined, { cachedConfirmed: true }).length, 0);
});


test('a new price suggests 10% of input and cannot be saved without confirmation', () => {
  const initial = { ...priceDraft(), model: 'gpt-new', outputUsdPerMTok: '4' };
  const draft = updatePriceDraft(initial, 'inputUsdPerMTok', '1.23', true);
  assert.equal(draft.cachedInputUsdPerMTok, '0.123');
  assert.equal(updatePriceDraft(draft, 'inputUsdPerMTok', '0.000016', true).cachedInputUsdPerMTok, '0.000002');
  assert.equal(updatePriceDraft(draft, 'inputUsdPerMTok', '', true).cachedInputUsdPerMTok, '');
  assert.match(priceProblems(draft, []).join(), /confirm the published cached-input rate/);
  assert.deepEqual(priceProblems(draft, [], undefined, { cachedConfirmed: true }), []);
});
test('a manual cached-input override and existing rates do not track changes to input', () => {
  const draft = { ...priceDraft(), model: 'gpt-new', cachedInputUsdPerMTok: '0.75', outputUsdPerMTok: '4' };
  const override = updatePriceDraft(draft, 'inputUsdPerMTok', '2', false);
  assert.equal(priceBody(override).cachedInputUsdPerMTok, 0.75);
  assert.match(priceProblems(override, []).join(), /confirm the published cached-input rate/);
  const edit = updatePriceDraft(priceDraft(saved), 'inputUsdPerMTok', '3', false);
  assert.deepEqual(priceProblems(edit, [saved.model], saved), []);
  assert.deepEqual(priceBody(edit), { ...saved, inputUsdPerMTok: 3 });
});
