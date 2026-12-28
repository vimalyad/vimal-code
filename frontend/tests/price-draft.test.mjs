import test from 'node:test';
import assert from 'node:assert/strict';
import { priceBody, priceDraft, priceProblems } from '../src/admin/priceDraft.ts';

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
  assert.deepEqual(priceProblems(draft, [], saved, true), []);
  assert.deepEqual(priceBody(draft), { ...saved, longContextTokens: null, longInputUsdPerMTok: null, longCachedInputUsdPerMTok: null, longOutputUsdPerMTok: null });
});
test('incomplete prices and accidental overwrites are refused', () => {
  const draft = priceDraft(saved);
  assert.match(priceProblems({ ...draft, longOutputUsdPerMTok: '' }, [], saved).join(), /large-request input and output/);
  assert.match(priceProblems({ ...draft, longContextTokens: '' }, [], saved).join(), /how many input tokens/);
  assert.match(priceProblems({ ...draft, outputUsdPerMTok: '' }, [], saved).join(), /cached input and output rates/);
  assert.match(priceProblems(draft, ['gpt-5.4']).join(), /already has a price/);
  assert.equal(priceProblems({ ...draft, ...none }, []).length, 0);
});
