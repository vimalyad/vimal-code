import { nextNumberedName, subscriptionAccountDefaults } from '../src/shared/formDefaults.ts';
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { keepKeysMounted, whileIssuingAdminKey, whileIssuingKey } from '../src/shared/keyNavigation.ts';
import { reservationFields, supportsReservation } from '../src/admin/reservation.ts';

test('Back during key issuance restores the issuing page without storing a reveal or locking later navigation', async t => {
  const pushes = [];
  globalThis.location = { hash: '#/settings/managed-keys/m1' };
  globalThis.history = { pushState(...args) { pushes.push(args); location.hash = args[2]; } };
  t.after(() => { delete globalThis.location; delete globalThis.history; });
  const create = Promise.withResolvers();
  const rotate = Promise.withResolvers();
  const first = whileIssuingKey(() => create.promise);
  const second = whileIssuingKey(() => rotate.promise);
  location.hash = '#/overview';
  assert.equal(keepKeysMounted(), true);
  assert.equal(keepKeysMounted(), true); // popstate followed by hashchange
  assert.deepEqual(pushes, [[null, '', '#/settings/managed-keys/m1']]);
  create.resolve('one-time fixture');
  assert.equal(await first, 'one-time fixture');
  location.hash = '#/setup';
  assert.equal(keepKeysMounted(), true);
  rotate.reject(new Error('request failed'));
  await assert.rejects(second, /request failed/);
  location.hash = '#/overview';
  assert.equal(keepKeysMounted(), false);
  assert.equal(location.hash, '#/overview');
  assert.deepEqual(pushes[1], [null, '', '#/settings/managed-keys/m1']);
});

test('admin Direct API key creation keeps its page mounted until the key arrives', async t => {
  const issuing = '#/settings/virtual-keys';
  globalThis.location = { hash: issuing };
  globalThis.history = { pushState(_state, _title, hash) { location.hash = hash; } };
  t.after(() => { delete globalThis.location; delete globalThis.history; });
  const response = Promise.withResolvers();

  const created = whileIssuingAdminKey('/admin/direct-api-keys', 'POST', () => response.promise);
  location.hash = '#/overview';
  assert.equal(keepKeysMounted(), true);
  assert.equal(location.hash, issuing);
  response.resolve({ key: 'one-time fixture' });
  assert.deepEqual(await created, { key: 'one-time fixture' });
  location.hash = '#/overview';
  assert.equal(keepKeysMounted(), false);
  assert.equal(location.hash, '#/overview');
});

test('the Admin logo uses the guarded Overview fragment', async () => {
  const shell = await readFile(new URL('../src/shared/design/Shell.tsx', import.meta.url), 'utf8');
  const logo = shell.match(/<a className="logo" href=\{destinations \? '([^']+)' : '([^']+)'\}>/);
  assert.ok(logo, 'Expected the header logo link');
  assert.equal(logo[1], '#/overview');
  assert.equal(logo[2], '/');
});

test('only extra subscriptions can be reserved and hidden thresholds cannot invalidate a save', () => {
  assert.equal(supportsReservation({ seeded: true, kind: 'codex' }), false);
  assert.equal(supportsReservation({ seeded: false, kind: 'broker' }), false);
  assert.equal(supportsReservation({ seeded: false, kind: 'anthropic' }), true);
  assert.deepEqual(reservationFields(false, 'member', false, '5'), {
    reservedFor: null, reservedExclusive: true, spareBelowPercent: 80,
  });
  for (const draft of ['', '9', '101', '12.5']) {
    assert.equal(reservationFields(true, '', false, draft, 70).spareBelowPercent, 70);
    assert.equal(reservationFields(true, 'member', true, draft, 0).spareBelowPercent, 80);
  }
  assert.deepEqual(reservationFields(true, 'member', false, '60'), {
    reservedFor: 'member', reservedExclusive: false, spareBelowPercent: 60,
  });
});


test('new form names fill the first gap and avoid case and whitespace collisions', () => {
  assert.equal(nextNumberedName('Profile', ['Default', 'Profile 1', 'Profile 3']), 'Profile 2');
  assert.equal(nextNumberedName('Key', ['Personal', ' key 1 ', 'Key 2']), 'Key 3');
});

test('account defaults skip occupied names, IDs, labels and paths and follow provider', () => {
  const existing = [
    { name: 'Claude 1', id: 'primary', account: 'primary', credentialFile: null },
    { name: 'Other', id: 'claude-2', account: 'claude-3', credentialFile: '/run/control-usage-extra/claude-4' },
  ];
  assert.deepEqual(subscriptionAccountDefaults('anthropic', existing), {
    name: 'Claude 5', id: 'claude-5', account: 'claude-5', credential: '/run/control-usage-extra/claude-5',
  });
  assert.deepEqual(subscriptionAccountDefaults('codex', existing), {
    name: 'Codex 1', id: 'codex-1', account: 'codex-1', credential: '/run/control-usage-extra/codex-1',
  });
});
