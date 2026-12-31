import test from 'node:test';
import assert from 'node:assert/strict';
import { embeddingModel, example, optionsFor, setup } from '../src/shared/directApi.ts';

test('direct examples respect member and admin embedding rules and exclude unsafe model IDs', () => {
  const models = ['gpt-6-luna', "bad'model", '$(cmd)'];
  assert.deepEqual(optionsFor(models, false), { responses: ['gpt-6-luna'], embeddings: [embeddingModel] });
  assert.deepEqual(optionsFor(models, true), { responses: ['gpt-6-luna'], embeddings: [] });
  assert.deepEqual(optionsFor([embeddingModel], true), { responses: [], embeddings: [embeddingModel] });
});

test('setup prompts privately and tests models without a prompt', () => {
  for (const windows of [true, false]) {
    const cmd = setup('https://demo.example/gateway/api/v1', windows);
    assert.match(cmd, /demo.example\/gateway\/api\/v1/);
    assert.match(cmd, /DIRECT_API_BASE\/models/);
    assert.match(cmd, windows ? /-AsSecureString/ : /read -rs/);
    assert.doesNotMatch(cmd, /responses|embeddings/);
  }
});

test('examples use the selected model, environment and output limit', () => {
  for (const lang of ['Python', 'JavaScript', 'cURL']) {
    for (const windows of [true, false]) {
      const text = example(lang, 'responses', 'test-model', 80, windows);
      const vector = example(lang, 'embeddings', embeddingModel, 80, windows);
      for (const code of [text, vector]) {
        assert.match(code, /DIRECT_API_KEY/);
        assert.match(code, /DIRECT_API_BASE/);
        assert.doesNotMatch(code, /cuvk_|cudk_|chat.completions/);
      }
      assert.match(text, /test-model/);
      assert.match(text, /max_output_tokens["=: ]+80/);
      assert.match(text, /store["=: ]+false/i);
      assert.match(vector, /text-embedding-3-small/);
      assert.doesNotMatch(vector, /max_output_tokens|store/);
    }
  }
});
