// Run against the local mock preview in an isolated headless browser.
async (page) => {
  const requests = [];
  const record = request => {
    if (new URL(request.url()).pathname.endsWith('/session-summary')) requests.push(request);
  };
  page.on('request', record);
  try {
    const lookup = page.getByRole('searchbox', { name: 'Open a request by ID' });
    const panel = page.getByRole('complementary', { name: /^Request detail / });
    const open = async id => {
      await lookup.fill(id);
      await lookup.press('Enter');
      await panel.getByRole('button', { name: 'Refresh detail' }).waitFor();
    };
    await open('req-10000');
    await panel.getByRole('heading', { name: 'Time' }).waitFor();
    if (requests.length) throw new Error('Session summary was fetched before selecting its tab');
    await panel.getByRole('button', { name: 'Session summary', exact: true }).click();
    await panel.getByText('Added cursor pagination and preserved the selected team.').waitFor();
    if (requests.length !== 1 || requests[0].method() !== 'GET' ||
        !new URL(requests[0].url()).pathname.endsWith('/req-10000/session-summary')) {
      throw new Error('Expected one read-only lookup for the selected request');
    }
    await open('req-10048');
    await panel.getByText('No saved summary for this session. Status: pending.').waitFor();
    await open('req-10002');
    await panel.getByText('Session summary unavailable: this request has no recorded session ID.').waitFor();
    await open('direct-0');
    await panel.getByText('Session summaries are unavailable for Direct API requests.').waitFor();
    if (await panel.getByRole('heading', { name: 'Saved session summary' }).count()) {
      throw new Error('The previous summary leaked into another request');
    }
  } finally {
    page.off('request', record);
  }
}
