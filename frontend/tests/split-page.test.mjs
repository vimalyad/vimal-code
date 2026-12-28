import test from 'node:test';
import assert from 'node:assert/strict';
import { createElement, Suspense } from 'react';
import { renderToString } from 'react-dom/server';
import { readFile, rm, writeFile } from 'node:fs/promises';
import { stripTypeScriptTypes } from 'node:module';

const compiled = new URL('./.split-page-' + process.pid + '.mjs', import.meta.url); // Beside node_modules, so React resolves.
await writeFile(compiled, stripTypeScriptTypes(await readFile(new URL('../src/shared/page.ts', import.meta.url), 'utf8')));
const { splitPage } = await import(compiled).finally(() => rm(compiled));
const show = (page, props) => renderToString(createElement(Suspense, { fallback: 'Loading' }, createElement(page, props)));

test('a downloaded page renders at once instead of showing its loading state', async () => {
  const Page = splitPage(async () => ({ default: ({ name }) => 'Hello ' + name }));
  assert.match(show(Page, { name: 'Asha' }), /Loading/);
  await Page.preload();
  const html = show(Page, { name: 'Asha' });
  assert.match(html, /Hello Asha/); assert.doesNotMatch(html, /Loading/);
});

test('a failed preload is silent and the page is downloaded again when opened', async () => {
  let attempts = 0;
  const Page = splitPage(async () => { if (++attempts === 1) throw new TypeError('Failed to fetch'); return { default: () => 'Ready' }; });
  await Page.preload();
  assert.equal(attempts, 1);
  assert.match(show(Page), /Loading/); assert.equal(attempts, 2);
  await new Promise((resolve) => setTimeout(resolve));
  assert.match(show(Page), /Ready/);
});
