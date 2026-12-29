// Cloudflare Worker with a permanent workers.dev address. It forwards every request to the current Quick Tunnel.
// scripts/permanent_address.py uploads it and sets TUNNEL. Bodies stream through untouched; nothing is logged or stored.
const tunnel = /^https:\/\/(?!api\.)[a-z0-9-]+\.trycloudflare\.com$/;

function unreachable() {
  return new Response('{"error":{"type":"api_error","message":"The gateway is not reachable right now. Try again shortly."}}', {
    status: 503, headers: { 'Content-Type': 'application/json', 'Retry-After': '10', 'Cache-Control': 'no-store' } });
}

export default {
  async fetch(request, env) {
    if (!tunnel.test(env.TUNNEL)) return unreachable();
    const path = request.url.slice(new URL(request.url).origin.length);
    try {
      // One attempt only: a repeated model request could be charged twice.
      const response = await fetch(new Request(env.TUNNEL + path, request), { redirect: 'manual' });
      if (response.status !== 530) return response;
      await response.body?.cancel(); // Cloudflare's own "tunnel not connected" page.
    } catch { /* No answer; the error may name the tunnel, so it is not shown. */ }
    return unreachable();
  },
};
