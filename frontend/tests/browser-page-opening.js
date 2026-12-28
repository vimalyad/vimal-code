// Run on the mock admin page. Session answers are simulated, so nothing real is signed out.
async (page) => {
  const origin = new URL(page.url()).origin;
  const at = async (path) => {
    for (let tries = 0; page.url() !== origin + path; tries++) {
      if (tries > 80) throw new Error('Expected ' + path + ' but stayed on ' + page.url());
      await page.waitForTimeout(100);
    }
  };
  const check = (ok, message) => { if (!ok) throw new Error(message); };
  const json = (route, status, body = {}) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(body) });
  const open = async (hash) => { await page.goto('about:blank'); await page.goto(origin + '/manage' + hash); };
  const inspect = page.getByRole('button', { name: /^Inspect request / }).first();

  // First click on a tab: its data is requested without waiting out React's 300 ms fallback.
  await open('#/overview');
  await page.locator('.ux-tier').first().waitFor();
  await page.waitForTimeout(2500); // idle downloads
  for (const [hash, path] of [['#/requests', '/admin/request-search'], ['#/members', '/admin/members'], ['#/settings/budget', '/admin/broker/state']]) {
    const wait = await page.evaluate(([next, wanted]) => new Promise((resolve) => {
      const send = window.fetch, started = performance.now();
      window.fetch = (...call) => {
        if (String(call[0]).split('?')[0] === wanted) { window.fetch = send; resolve(performance.now() - started); }
        return send(...call);
      };
      location.hash = next;
    }), [hash, path]);
    check(wait < 200, `${hash} asked for its data after ${Math.round(wait)} ms`);
  }

  // An expired access cookie: /manage goes through the portal and comes back to the same page.
  let expired = true, refusal = 0; const calls = [];
  await page.route('**/manage', (route) => (expired ? route.fulfill({ status: 303, headers: { location: '/' } }) : route.fallback()));
  await page.route(/\/(admin|portal\/api)\//, async (route) => {
    const name = new URL(route.request().url()).pathname;
    if (name.startsWith('/portal/api/')) calls.push(name.split('/').at(-1));
    if (name === '/portal/api/refresh') {
      if (refusal) return json(route, refusal);
      expired = false;
      const session = await route.fetch({ url: origin + '/portal/api/session', method: 'GET', postData: undefined });
      return route.fulfill({ response: session });
    }
    return expired ? json(route, 401) : route.fallback();
  });
  await open('#/requests');
  await inspect.waitFor(); await at('/manage#/requests');
  check(calls.join() === 'session,refresh,session', 'Unexpected session calls: ' + calls);

  // A refresh outage offers a retry and keeps the page.
  await open('#/members'); await page.getByRole('heading', { name: 'Members', exact: true }).waitFor();
  expired = true; refusal = 503; await page.unroute('**/manage');
  await open('#/requests');
  await page.getByRole('button', { name: 'Retry session check' }).waitFor(); await at('/manage#/requests');
  refusal = 0; await page.getByRole('button', { name: 'Retry session check' }).click();
  await inspect.waitFor();

  // A login that ends while a page is open: sign in again and return to that page.
  expired = true; refusal = 401;
  await page.evaluate(() => { location.hash = '#/members'; });
  await at('/#/members'); await page.getByRole('button', { name: 'Sign in', exact: true }).first().waitFor();
  expired = false; refusal = 0; await page.reload();
  await at('/manage#/members'); await page.getByRole('heading', { name: 'Members', exact: true }).waitFor();

  // A deliberate sign-out does not remember the page.
  await page.route('**/portal/api/logout', (route) => { expired = true; refusal = 401; return json(route, 200, { signedOut: true }); });
  await page.locator('header details > summary').click();
  await page.getByRole('button', { name: 'Sign out', exact: true }).click();
  await at('/'); await page.getByRole('button', { name: 'Sign in', exact: true }).first().waitFor();
  await page.unrouteAll();

  // A failed download recovers when the page opens. A draft typed there survives the later preload and the paired page.
  let failures = 0;
  await page.route(/\/Routing-[^/]*\.js$/, (route) => (failures++ ? route.fallback() : route.abort()));
  await open('#/settings/routing-rules');
  const retries = page.getByLabel('Retries on transient errors');
  await retries.waitFor();
  check(failures > 1, 'The failed page was not downloaded again');
  const next = (await retries.inputValue()) === '3' ? '2' : '3';
  await retries.fill(next);
  await page.waitForTimeout(2500);
  await page.evaluate(() => { location.hash = '#/settings/model-mapping'; });
  await page.getByRole('combobox', { name: /Claude Opus is served by/ }).or(page.getByRole('button', { name: /Claude Opus is served by/ })).first().waitFor();
  await page.evaluate(() => { location.hash = '#/settings/routing-rules'; });
  await retries.waitFor();
  check((await retries.inputValue()) === next, 'The routing draft was lost');
  await page.unrouteAll();
}
