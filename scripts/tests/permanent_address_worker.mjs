// Runs deploy/permanent-address.js in Cloudflare's Workers runtime (workerd) against a local fake gateway. Contacts nothing outside.
// Install workerd and ws outside the repository, then: node scripts/tests/permanent_address_worker.mjs FOLDER_WITH_NODE_MODULES
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { createRequire } from 'node:module';
import { connect } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { gzipSync } from 'node:zlib';

const load = createRequire(resolve(process.argv[2], 'package.json'));
const workerd = load('workerd').default, { WebSocket, WebSocketServer } = load('ws');
const wait = (ms) => new Promise((done) => setTimeout(done, ms));
const hash = (data) => createHash('sha256').update(data).digest('hex');
const TUNNEL = 'https://fake-gateway-name.trycloudflare.com';
const packed = gzipSync('compressed '.repeat(500));
const seen = [], state = { chunks: 0, uploadClosed: 0, streamClosed: 0 };

const gateway = createServer(async (req, res) => {
  seen.push({ method: req.method, url: req.url, headers: req.headers, raw: req.rawHeaders });
  const path = req.url.split('?')[0];
  if (path === '/stream') {
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
    res.on('close', () => { if (!res.writableFinished) state.streamClosed = Date.now(); });
    for (let n = 0; n < 12 && !res.destroyed; n++) { res.write(`data: ${n} ${Date.now()}\n\n`); await wait(250); }
    return res.end();
  }
  if (path === '/upload') {
    const digest = createHash('sha256'); let size = 0;
    req.on('close', () => { if (!req.complete) state.uploadClosed = Date.now(); });
    try { for await (const chunk of req) { state.chunks++; state.first ??= Date.now(); digest.update(chunk); size += chunk.length; } } catch { return; }
    return res.end(JSON.stringify({ size, hash: digest.digest('hex') }));
  }
  if (path === '/large') { const block = Buffer.alloc(1 << 20, 'x'); for (let n = 0; n < 40; n++) if (!res.write(block)) await once(res, 'drain'); return res.end(); }
  if (path === '/redirect') { res.writeHead(303, { Location: '/', 'Set-Cookie': ['a=1; Secure; HttpOnly; Path=/; SameSite=Strict', 'b=2; Path=/portal/api'] }); return res.end(); }
  if (path === '/packed') { res.writeHead(200, { 'Content-Encoding': 'gzip', 'Content-Type': 'text/plain' }); return res.end(packed); }
  if (path === '/busy') { res.writeHead(529, { 'Retry-After': '7', 'X-Meter-Request-Id': 'r1' }); return res.end('{"error":"busy"}'); }
  if (path === '/disconnected') { res.writeHead(530); return res.end('error code: 1033 fake-gateway-name'); }
  if (path === '/reset') return req.socket.destroy();
  for await (const _ of req); res.end('ok');
});
const sockets = new WebSocketServer({ server: gateway, path: '/browser/extension' });
sockets.on('connection', (socket, req) => {
  seen.push({ url: req.url, headers: req.headers });
  socket.on('message', (data, binary) => (data.toString() === 'close' ? socket.close(4401, 'Unknown key') : socket.send(data, { binary })));
});
gateway.listen(0, '127.0.0.1'); await once(gateway, 'listening');

/** Every outgoing request goes to the fake gateway, whatever its address says. */
const start = async (tunnel, port = gateway.address().port) => {
  const folder = await mkdtemp(join(tmpdir(), 'permanent-address-')), text = JSON.stringify;
  await writeFile(join(folder, 'config.capnp'), `using Workerd = import "/workerd/workerd.capnp";
const config :Workerd.Config = (
  services = [(name = "main", worker = .main), (name = "gateway", external = (address = "127.0.0.1:${port}", http = ()))],
  sockets = [(name = "http", address = "127.0.0.1:0", http = (), service = "main")]);
const main :Workerd.Worker = (modules = [(name = "worker.js", esModule = ${text(await readFile('deploy/permanent-address.js', 'utf8'))})],
  compatibilityDate = "2026-12-01", bindings = [(name = "TUNNEL", text = ${text(tunnel)})], globalOutbound = "gateway");\n`);
  const child = spawn(workerd, ['serve', '--control-fd=3', join(folder, 'config.capnp')], { stdio: ['ignore', 'pipe', 'pipe', 'pipe'] });
  let output = ''; child.stdout.on('data', (data) => { output += data; }); child.stderr.on('data', (data) => { output += data; });
  const event = await Promise.race([once(child.stdio[3], 'data'), once(child, 'exit').then(() => { throw new Error(output); })]);
  return { base: new URL('http://127.0.0.1:' + JSON.parse(event[0].toString().split('\n')[0]).port), output: () => output,
    worker: { dispose: async () => { const exit = once(child, 'exit'); child.kill(); await exit; await rm(folder, { recursive: true }); } } };
};
/** A plain HTTP client, so nothing is decoded or joined on the way. */
const call = (base, path, { method = 'GET', headers = {}, body } = {}) => new Promise((done, fail) => {
  const req = request({ host: base.hostname, port: base.port, path, method, headers }, async (res) => {
    const chunks = []; try { for await (const chunk of res) chunks.push(chunk); } catch (error) { return fail(error); }
    done({ status: res.statusCode, headers: res.headers, body: Buffer.concat(chunks) });
  });
  req.on('error', fail); req.end(body);
});
const pass = (name, detail = '') => console.log('ok   ' + name + (detail && ' · ' + detail));
const { worker, base, output } = await start(TUNNEL);
try {
  // Requests arrive unchanged.
  const odd = '/portal/api//x%2Fy/%E0%A4%85?a=1&a=2&empty=&q=%20+%27';
  await call(base, odd, { method: 'PATCH', body: '{"n":1}', headers: { Authorization: 'Bearer key', Cookie: 'meter_session=s; other=o', 'X-CSRF-Token': 't', 'X-Portal-Request': '1',
    'Sec-Fetch-Site': 'same-origin', Origin: 'https://vimal-code.team.workers.dev', 'Content-Type': 'application/json', 'anthropic-beta': 'a,b' } });
  const got = seen.at(-1);
  assert.equal(got.method, 'PATCH'); assert.equal(got.url, odd); assert.equal(got.headers.host, new URL(TUNNEL).host);
  for (const [name, value] of Object.entries({ authorization: 'Bearer key', cookie: 'meter_session=s; other=o', 'x-csrf-token': 't', 'x-portal-request': '1', 'sec-fetch-site': 'same-origin',
    origin: 'https://vimal-code.team.workers.dev', 'content-type': 'application/json', 'anthropic-beta': 'a,b', 'content-length': '7' })) assert.equal(got.headers[name], value, name);
  assert.deepEqual(Object.keys(got.headers).filter((name) => name.startsWith('cf-') || name.startsWith('x-forwarded')), [], 'the Worker itself adds no address headers');
  await call(base, '//evil.example/x'); assert.equal(seen.at(-1).url, '//evil.example/x'); assert.equal(seen.at(-1).headers.host, new URL(TUNNEL).host);
  await call(base, '/@evil.example/'); assert.equal(seen.at(-1).headers.host, new URL(TUNNEL).host);
  pass('method, path, query and headers', 'only Host changes');

  // Replies return unchanged.
  const redirect = await call(base, '/redirect');
  assert.equal(redirect.status, 303); assert.equal(redirect.headers.location, '/'); assert.equal(redirect.headers['set-cookie'].length, 2);
  const zipped = await call(base, '/packed', { headers: { 'Accept-Encoding': 'gzip' } });
  assert.equal(zipped.headers['content-encoding'], 'gzip'); assert.deepEqual(zipped.body, packed);
  const busy = await call(base, '/busy'); assert.equal(busy.status, 529); assert.equal(busy.headers['retry-after'], '7'); assert.equal(busy.headers['x-meter-request-id'], 'r1');
  assert.equal((await call(base, '/', { method: 'HEAD' })).body.length, 0);
  pass('redirects, both cookies, compression and gateway errors');

  // Events arrive one by one.
  const lags = [], arrivals = [];
  const stream = await fetch(new URL('/stream', base));
  for await (const chunk of stream.body) for (const [, n, at] of Buffer.from(chunk).toString().matchAll(/data: (\d+) (\d+)/g)) { assert.equal(Number(n), lags.length); lags.push(Date.now() - at); arrivals.push(Date.now()); }
  assert.equal(lags.length, 12); assert.ok(Math.max(...lags) < 150, 'slowest event ' + Math.max(...lags)); assert.ok(arrivals.at(-1) - arrivals[0] > 2500);
  pass('event stream in order', `slowest event ${Math.max(...lags)} ms late over ${arrivals.at(-1) - arrivals[0]} ms`);

  // Large bodies stream both ways.
  const big = randomBytes(30 << 20);
  const answer = JSON.parse((await call(base, '/upload', { method: 'POST', body: big, headers: { 'Content-Length': big.length } })).body);
  assert.deepEqual(answer, { size: big.length, hash: hash(big) }); assert.equal(seen.at(-1).headers['content-length'], String(big.length));
  assert.equal((await call(base, '/large')).body.length, 40 << 20);
  state.first = undefined;
  const slow = request({ host: base.hostname, port: base.port, path: '/upload', method: 'POST', headers: { 'Transfer-Encoding': 'chunked' } });
  const replied = once(slow, 'response'); slow.write(big.subarray(0, 1 << 20)); await wait(500);
  assert.ok(state.first, 'the first part must arrive before the last is sent'); slow.end(big.subarray(1 << 20)); (await replied)[0].resume();
  pass('30 MB up and 40 MB down', 'hash equal; the first part reaches the gateway while the rest is unsent');

  // A client that leaves stops the work.
  const abort = new AbortController(), leaving = await fetch(new URL('/stream', base), { signal: abort.signal });
  await leaving.body.getReader().read(); const left = Date.now(); state.streamClosed = 0; abort.abort(); await wait(1500);
  assert.ok(state.streamClosed, 'the gateway must see the cancelled reply'); const replyStop = state.streamClosed - left;
  const half = connect(base.port, base.hostname); await once(half, 'connect');
  half.write('POST /upload HTTP/1.1\r\nHost: x\r\nContent-Length: 1000000\r\n\r\n' + 'x'.repeat(1000)); await wait(300); half.destroy(); await wait(1500);
  assert.ok(state.uploadClosed, 'the gateway must see the cancelled upload');
  pass('cancelling a reply or an upload reaches the gateway', `reply stopped after ${replyStop} ms`);

  // WebSocket.
  const socket = new WebSocket(new URL('/browser/extension?v=1', base).href.replace('http', 'ws'), { headers: { Origin: 'chrome-extension://abc' } });
  await once(socket, 'open'); assert.equal(seen.at(-1).url, '/browser/extension?v=1'); assert.equal(seen.at(-1).headers.origin, 'chrome-extension://abc');
  socket.send('hello'); assert.equal((await once(socket, 'message'))[0].toString(), 'hello');
  const frame = randomBytes(900_000); socket.send(frame); const [echo, binary] = await once(socket, 'message'); assert.ok(binary); assert.equal(hash(echo), hash(frame));
  socket.send('close'); const [code, reason] = await once(socket, 'close'); assert.equal(code, 4401); assert.equal(reason.toString(), 'Unknown key');
  pass('WebSocket text, 900 KB binary and close code');

  // Failures: a clear 503, one attempt, no internal names.
  const failed = async (reply, name) => { const r = await reply; assert.equal(r.status, 503, name); assert.equal(r.headers['retry-after'], '10'); assert.ok(JSON.parse(r.body).error.message); assert.doesNotMatch(r.body.toString(), /trycloudflare|fake-gateway|1033/); };
  for (const path of ['/disconnected', '/reset']) {
    const before = seen.length; await failed(call(base, path, { method: 'POST', body: '{}' }), path);
    await wait(300); assert.equal(seen.length - before, 1, path + ' must be sent once');
  }
  const down = await start(TUNNEL, 9); await failed(call(down.base, '/'), 'down'); await down.worker.dispose();
  pass('unreachable tunnel', '503 with Retry-After; each request sent once');

  const before = seen.length;
  for (const target of ['https://evil.example', 'http://name.trycloudflare.com', 'https://api.trycloudflare.com', 'https://a.b.trycloudflare.com', 'https://name.trycloudflare.com.evil.example',
    'https://evil.example/.trycloudflare.com', 'https://name.trycloudflare.com@evil.example', 'https://name.trycloudflare.com/x', 'https://name.trycloudflare.com\n', '']) {
    const bad = await start(target); await failed(call(bad.base, '/', { headers: { Authorization: 'Bearer key' } }), target); await bad.worker.dispose();
  }
  assert.equal(seen.length, before);
  pass('any other target is refused', 'nothing was sent');
  assert.doesNotMatch(output(), /Bearer|meter_session|hello/); pass('nothing from the traffic was logged');
} finally { await worker.dispose(); for (const client of sockets.clients) client.terminate(); gateway.closeAllConnections(); gateway.close(); }
