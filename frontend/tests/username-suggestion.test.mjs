import assert from 'node:assert/strict';
import { test } from 'node:test';
import { suggestUsername } from '../src/portal/usernameSuggestion.ts';

test('suggests a valid username from a name, without requiring an email', () => {
  assert.equal(suggestUsername('  Jane  Doe '), 'jane.doe');
  assert.equal(suggestUsername('Élodie D’Amico'), 'elodie.d.amico');
  assert.equal(suggestUsername('李'), '');
  assert.equal(suggestUsername('Al'), '');
  assert.match(suggestUsername('a'.repeat(60)), /^[a-z0-9][a-z0-9_.-]{2,39}$/);
});
