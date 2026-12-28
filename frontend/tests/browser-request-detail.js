// Run on the Requests page of the local mock preview in an isolated headless browser.
async (page) => {
  const panel = page.getByRole('complementary', { name: /^Request detail / });
  const sections = panel.getByRole('group', { name: 'Request detail sections' });
  const section = name => sections.getByRole('button', { name, exact: true });
  const control = name => panel.getByRole('button', { name, exact: true });
  const tabNames = ['Summary', 'Session summary', 'Conversation', 'Response', 'Events', 'Headers', 'Usage & category'];
  const inspect = page.getByRole('button', { name: /^Inspect request / });
  for (const width of [1440, 768, 390, 320]) {
    await page.setViewportSize({ width, height: 900 });
    await inspect.first().click();
    await section('Summary').click();
    await panel.getByRole('heading', { name: /^Time\b/ }).waitFor();
    await panel.getByRole('heading', { name: 'Request detail', exact: true }).waitFor();
    if (await panel.getByRole('button', { name: 'Download JSON' }).count()) {
      throw new Error('Download JSON is still present in the drawer');
    }
    for (const button of [...tabNames.map(section), ...['Newer request', 'Older request', 'Refresh detail', 'Close panel'].map(control)]) {
      const box = await button.boundingBox();
      if (!box || box.x < 0 || box.x + box.width > width + 1 || box.y < 0 || box.y + box.height > 900) {
        throw new Error(`Request drawer control is clipped at ${width}px: ${await button.textContent()}`);
      }
    }
    if (await panel.locator('header').evaluate(header => header.scrollWidth > header.clientWidth)) {
      throw new Error(`Request drawer header overflows at ${width}px`);
    }
    const original = await panel.getAttribute('aria-label');
    await control('Older request').click();
    if (await panel.getAttribute('aria-label') === original) throw new Error('Older request did not navigate');
    await control('Newer request').click();
    if (await panel.getAttribute('aria-label') !== original) throw new Error('Newer request did not return to the original request');
    await panel.getByRole('heading', { name: /^Time\b/ }).waitFor();
    const refreshed = page.waitForResponse(response => response.url().includes('/admin/request-search/') && response.url().endsWith('/summary') && response.ok());
    await control('Refresh detail').click();
    await refreshed;
    await section('Conversation').click();
    await panel.getByRole('button', { name: 'Raw JSON', exact: true }).click();
    await panel.locator('pre').waitFor();
    await section('Response').click();
    await panel.locator('.rq-message').first().waitFor();
    await section('Events').click();
    await panel.getByText('reported stored events', { exact: false }).waitFor();
    await section('Headers').click();
    await panel.getByRole('heading', { name: 'Response', exact: true }).waitFor();
    await section('Usage & category').click();
    await panel.getByRole('button', { name: 'Save manual category' }).waitFor();
    if (width === 320) await page.keyboard.press('Escape');
    else await control('Close panel').click();
    await panel.waitFor({ state: 'detached' });
    if (!await inspect.first().evaluate(button => document.activeElement === button)) throw new Error('Focus did not return to the request');
  }
}
