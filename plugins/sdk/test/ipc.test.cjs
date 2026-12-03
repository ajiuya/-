'use strict';

const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');
const {
  CoalescedEventSender, DEFAULT_AUTH_TIMEOUT_MS, DEFAULT_CHUNK_BYTES, DEFAULT_REQUEST_TIMEOUT_MS,
  FrameDecoder, FrameType, IPC_HEADER_BYTES, IPC_MAGIC, IPC_VERSION, IpcError,
  MAX_META_BYTES, MAX_PAYLOAD_BYTES, PluginIpcServer, binaryResult, encodeFrame
} = require('../dist/index.js');

const hasCode = code => error => error instanceof IpcError && error.code === code;
const nextTick = () => new Promise(resolve => setImmediate(resolve));
const STREAM_WINDOW_BYTES = 256 * 1024;
const frameCost = frame => Math.max(4096, encodeFrame(frame).length);
const deferred = () => {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
};

function queueReader(emitter, event, decode) {
  const queue = [];
  const waiters = [];
  let closed = false;
  emitter.on(event, data => {
    for (const value of decode(data)) {
      if (waiters.length) waiters.shift().resolve(value);
      else queue.push(value);
    }
  });
  const close = () => {
    closed = true;
    for (const entry of waiters.splice(0)) entry.reject(new Error('Reader closed'));
  };
  return {
    close,
    next(timeoutMs = 5000) {
      if (queue.length) return Promise.resolve(queue.shift());
      if (closed) return Promise.reject(new Error('Reader closed'));
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          waiters.splice(waiters.indexOf(entry), 1);
          reject(new Error('Timed out waiting for data'));
        }, timeoutMs);
        const entry = {
          resolve: value => { clearTimeout(timer); resolve(value); },
          reject: error => { clearTimeout(timer); reject(error); }
        };
        waiters.push(entry);
      });
    },
    get length() { return queue.length; }
  };
}

async function connect(socketPath) {
  const socket = net.connect({ path: socketPath });
  const decoder = new FrameDecoder();
  const reader = queueReader(socket, 'data', data => decoder.push(data));
  const closed = new Promise(resolve => socket.once('close', () => { reader.close(); resolve(); }));
  socket.on('error', () => {});
  await once(socket, 'connect');
  return {
    socket, closed, reader,
    send: frame => socket.write(encodeFrame(frame)),
    next: timeout => reader.next(timeout),
    close: () => socket.destroy()
  };
}

async function fixture(t, options = {}, cleanupCode) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ajiu-ipc-'));
  const socketPath = path.join(dir, 'ipc.sock');
  const errors = [];
  const server = new PluginIpcServer({ socketPath, token: 'fixture-secret', onError: error => errors.push(error), ...options });
  t.after(async () => {
    if (cleanupCode) await assert.rejects(server.close(), hasCode(cleanupCode));
    else await server.close();
    fs.rmSync(dir, { recursive: true, force: true });
  });
  await server.start();
  return { server, socketPath, errors };
}

async function authenticate(socketPath, token = 'fixture-secret') {
  const client = await connect(socketPath);
  client.send({ type: FrameType.PING, streamId: 0, meta: { token } });
  assert.deepEqual(await client.next(), { type: FrameType.PONG, streamId: 0, meta: { ok: true }, payload: Buffer.alloc(0) });
  return client;
}

function request(client, id, method, params = {}, payload) {
  client.send({ type: FrameType.REQ, streamId: id, meta: { method, params }, payload });
}

async function collectStream(client, id) {
  const chunks = [];
  let header;
  while (true) {
    const frame = await client.next();
    assert.equal(frame.streamId, id);
    if (frame.type === FrameType.RESP) header = frame.meta;
    else if (frame.type === FrameType.STREAM_DATA) chunks.push(frame.payload);
    else return { header, end: frame, payload: Buffer.concat(chunks) };
  }
}

test('wire header matches independent 16-byte versioned big-endian fixture', () => {
  const encoded = encodeFrame({ type: FrameType.REQ, streamId: 1, meta: { x: 1 }, payload: Buffer.from([0, 255]) });
  assert.equal(encoded.toString('hex'), '414301010000000100000007000000027b2278223a317d00ff');
  assert.equal(IPC_HEADER_BYTES, 16);
  assert.equal(IPC_MAGIC, 0x4143);
  assert.equal(IPC_VERSION, 1);
  assert.equal(DEFAULT_AUTH_TIMEOUT_MS, 5000);
  assert.equal(DEFAULT_REQUEST_TIMEOUT_MS, 120000);
});

test('all frame types survive sticky packets and byte-by-byte splits', () => {
  const originals = Object.values(FrameType).map(type => ({ type, streamId: type, meta: { type }, payload: Buffer.from([type, 0]) }));
  const wire = Buffer.concat(originals.map(encodeFrame));
  assert.deepEqual(new FrameDecoder().push(wire), originals);
  const decoder = new FrameDecoder();
  const actual = [];
  for (const byte of wire) actual.push(...decoder.push(Buffer.from([byte])));
  assert.deepEqual(actual, originals);
  assert.equal(new FrameDecoder().push(encodeFrame({ type: FrameType.PING, streamId: 0 }))[0].meta, undefined);
});

test('codec rejects invalid headers, non-object metadata, invalid UTF-8 and oversized lengths', () => {
  for (const [offset, value, code] of [[0, 0, 'INVALID_MAGIC'], [2, 9, 'UNSUPPORTED_VERSION'], [3, 99, 'INVALID_FRAME_TYPE']]) {
    const frame = encodeFrame({ type: FrameType.PING, streamId: 0 });
    frame[offset] = value;
    assert.throws(() => new FrameDecoder().push(frame), hasCode(code));
  }
  for (const [offset, value, code] of [[8, MAX_META_BYTES + 1, 'META_TOO_LARGE'], [12, MAX_PAYLOAD_BYTES + 1, 'PAYLOAD_TOO_LARGE']]) {
    const frame = encodeFrame({ type: FrameType.REQ, streamId: 1 });
    frame.writeUInt32BE(value, offset);
    assert.throws(() => new FrameDecoder().push(frame), hasCode(code));
  }
  for (const raw of [Buffer.from('null'), Buffer.from('[]'), Buffer.from('42'), Buffer.from('{'), Buffer.from([0xff])]) {
    const header = encodeFrame({ type: FrameType.REQ, streamId: 1 });
    header.writeUInt32BE(raw.length, 8);
    assert.throws(() => new FrameDecoder().push(Buffer.concat([header, raw])), hasCode('INVALID_META_JSON'));
  }
  for (const streamId of [-1, 1.5, 0x100000000]) assert.throws(() => encodeFrame({ type: FrameType.REQ, streamId }), hasCode('INVALID_STREAM_ID'));
  assert.throws(() => encodeFrame({ type: 0, streamId: 0 }), hasCode('INVALID_FRAME_TYPE'));
  assert.throws(() => encodeFrame({ type: FrameType.REQ, streamId: 1, meta: null }), hasCode('INVALID_META_JSON'));
  assert.throws(() => encodeFrame({ type: FrameType.REQ, streamId: 1, meta: { text: 'x'.repeat(MAX_META_BYTES) } }), hasCode('META_TOO_LARGE'));
  assert.throws(() => encodeFrame({ type: FrameType.REQ, streamId: 1, payload: Buffer.alloc(MAX_PAYLOAD_BYTES + 1) }), hasCode('PAYLOAD_TOO_LARGE'));
});

test('existing socket paths are preserved and newly bound sockets use mode 0600', async t => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ajiu-ipc-existing-'));
  const socketPath = path.join(dir, 'keep');
  fs.writeFileSync(socketPath, 'keep');
  const server = new PluginIpcServer({ socketPath, token: 'secret' });
  try {
    await assert.rejects(server.start(), hasCode('IPC_SOCKET_EXISTS'));
    await server.close();
    assert.equal(fs.readFileSync(socketPath, 'utf8'), 'keep');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
  const env = await fixture(t);
  assert.equal(fs.statSync(env.socketPath).mode & 0o777, 0o600);
  await env.server.close();
  await env.server.close();
  assert.equal(fs.existsSync(env.socketPath), false);
});

test('close during listen waits for cleanup and a closed server cannot be restarted', { timeout: 3000 }, async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ajiu-ipc-lifecycle-'));
  const socketPath = path.join(dir, 'ipc.sock');
  const server = new PluginIpcServer({ socketPath, token: 'secret' });
  try {
    const starting = server.start();
    await server.close();
    await starting;
    assert.equal(fs.existsSync(socketPath), false);
    assert.equal(server.isReady, false);
    await assert.rejects(server.start(), hasCode('IPC_CLOSED'));
  } finally {
    await server.close();
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test('authentication requires PING zero with exact token and no raw payload, and expires idle peers', async t => {
  let invoked = 0;
  const { socketPath, server, errors } = await fixture(t, { authTimeoutMs: 40, onRequest: () => { invoked++; } });
  for (const frame of [
    { type: FrameType.REQ, streamId: 1, meta: { method: 'echo' } },
    { type: FrameType.PING, streamId: 0, meta: { token: 'wrong' } },
    { type: FrameType.PING, streamId: 1, meta: { token: 'fixture-secret' } },
    { type: FrameType.PING, streamId: 0, meta: { token: 'fixture-secret' }, payload: Buffer.from('raw') }
  ]) {
    const client = await connect(socketPath);
    client.send(frame);
    await client.closed;
    assert.equal(server.isReady, false);
  }
  const idle = await connect(socketPath);
  await idle.closed;
  assert.equal(invoked, 0);
  assert.equal(JSON.stringify(errors).includes('fixture-secret'), false);
  const client = await authenticate(socketPath);
  assert.equal(server.isReady, true);
  client.close();
});

test('authenticated UDS supports bidirectional JSON/binary/errors and exact event metadata', async t => {
  const events = [];
  const env = await fixture(t, {
    onEvent: (...event) => events.push(event),
    onRequest: (method, params, context) => {
      if (method === 'echo') return { params, streamId: context.streamId };
      if (method === 'binary') return binaryResult(Buffer.concat([Buffer.from('rx:'), context.payload]), { size: context.payload.length });
      throw new IpcError('TEST_ERROR', 'test error');
    }
  });
  const client = await authenticate(env.socketPath);
  request(client, 1, 'echo', { text: 'hi' });
  assert.deepEqual((await client.next()).meta.result, { params: { text: 'hi' }, streamId: 1 });
  request(client, 2, 'binary', {}, Buffer.from('hi'));
  const raw = await client.next();
  assert.deepEqual(raw.meta, { size: 2 });
  assert.equal(raw.payload.toString(), 'rx:hi');
  request(client, 3, 'failure');
  assert.deepEqual((await client.next()).meta, { code: 'TEST_ERROR', message: 'test error' });
  const outbound = env.server.sendRequest('host.app.info', {});
  const frame = await client.next();
  assert.equal(frame.streamId, 0x80000001);
  assert.deepEqual(frame.meta, { method: 'host.app.info', params: {} });
  client.send({ type: FrameType.RESP, streamId: frame.streamId, meta: { result: { versionName: '1' } } });
  assert.deepEqual(await outbound, { versionName: '1' });
  env.server.sendEvent('tick', { count: 1 }, Buffer.from('event'));
  const event = await client.next();
  assert.equal(event.streamId, 0);
  assert.deepEqual(event.meta, { name: 'tick', payload: { count: 1 } });
  assert.equal(event.payload.toString(), 'event');
  client.send({ type: FrameType.EVENT, streamId: 0, meta: { name: 'host.tick', payload: null }, payload: Buffer.from('host') });
  request(client, 4, 'echo');
  await client.next();
  assert.deepEqual(events, [['host.tick', null, Buffer.from('host')]]);
  client.close();
});

test('5 MiB response chunks interleave fast calls and preserve bytes', async t => {
  const large = Buffer.alloc(5 * 1024 * 1024 + 123, 0xab);
  const env = await fixture(t, { onRequest: method => method === 'large' ? binaryResult(large, { size: large.length }) : { fast: true } });
  const client = await authenticate(env.socketPath);
  request(client, 1, 'large');
  request(client, 2, 'fast');
  const chunks = [];
  let fastBeforeEnd = false;
  let ended = false;
  let seenFast = false;
  while (!ended || !seenFast) {
    const frame = await client.next();
    if (frame.streamId === 2) {
      assert.deepEqual(frame.meta.result, { fast: true });
      fastBeforeEnd = !ended;
      seenFast = true;
    } else if (frame.type === FrameType.RESP) assert.equal(frame.meta.streamed, true);
    else if (frame.type === FrameType.STREAM_DATA) {
      assert.ok(frame.payload.length <= DEFAULT_CHUNK_BYTES);
      chunks.push(frame.payload);
    } else if (frame.type === FrameType.STREAM_END) ended = true;
  }
  assert.equal(fastBeforeEnd, true);
  assert.deepEqual(Buffer.concat(chunks), large);
  client.close();
});

test('chunked requests and JSON responses use params, encoding and stream termination', async t => {
  const json = { text: 'x'.repeat(150 * 1024) };
  const env = await fixture(t, { onRequest: (method, params, context) => method === 'json' ? json : { size: context.payload.length, value: params.value } });
  const client = await authenticate(env.socketPath);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', params: { value: 7 }, streamed: true } });
  client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: Buffer.alloc(70000) });
  client.send({ type: FrameType.STREAM_END, streamId: 1, payload: Buffer.alloc(123) });
  assert.deepEqual((await client.next()).meta.result, { size: 70123, value: 7 });
  request(client, 2, 'json');
  const response = await collectStream(client, 2);
  assert.equal(response.header.encoding, 'json');
  assert.equal(response.header.streamed, true);
  assert.equal(response.end.type, FrameType.STREAM_END);
  assert.deepEqual(JSON.parse(response.payload.toString()), json);
  const pending = env.server.sendRequest('host.upload', { value: 9 }, Buffer.alloc(140 * 1024, 0xcd));
  const header = await client.next();
  assert.equal(header.meta.streamed, true);
  const upload = await collectStream(client, header.streamId);
  assert.deepEqual(upload.payload, Buffer.alloc(140 * 1024, 0xcd));
  const body = Buffer.from(JSON.stringify(json));
  client.send({ type: FrameType.RESP, streamId: header.streamId, meta: { streamed: true, encoding: 'json' } });
  client.send({ type: FrameType.STREAM_DATA, streamId: header.streamId, payload: body.subarray(0, 90000) });
  client.send({ type: FrameType.STREAM_END, streamId: header.streamId, payload: body.subarray(90000) });
  assert.deepEqual(await pending, json);
  client.close();
});

test('async iterables stream data, return metadata and abort on peer cancellation', async t => {
  let aborted;
  let cleaned = false;
  const env = await fixture(t, { onRequest: (method, _params, context) => (async function* () {
    if (method === 'complete') {
      yield { meta: { part: 1 }, payload: Buffer.from('a') };
      yield Buffer.from('b');
      return { complete: true };
    }
    try {
      yield { phase: 'waiting' };
      await new Promise(resolve => context.signal.addEventListener('abort', resolve, { once: true }));
    } finally {
      aborted = context.signal.aborted;
      cleaned = true;
    }
  })() });
  const client = await authenticate(env.socketPath);
  request(client, 1, 'complete');
  const result = await collectStream(client, 1);
  assert.equal(result.payload.toString(), 'ab');
  assert.deepEqual(result.end.meta, { ok: true, result: { complete: true } });
  request(client, 2, 'cancel');
  assert.deepEqual((await client.next()).meta, { phase: 'waiting' });
  client.send({ type: FrameType.STREAM_END, streamId: 2, meta: { cancelled: true } });
  assert.deepEqual((await client.next()).meta, { cancelled: true });
  await nextTick();
  assert.equal(aborted, true);
  assert.equal(cleaned, true);
  client.close();
});

test('outbound deadlines cancel once, ignore late responses and preserve the next request', async t => {
  const env = await fixture(t);
  const client = await authenticate(env.socketPath);
  const pending = env.server.sendRequest('host.slow', {}, undefined, 30);
  const rejected = assert.rejects(pending, hasCode('IPC_TIMEOUT'));
  const header = await client.next();
  await rejected;
  const cancel = await client.next();
  assert.equal(cancel.streamId, header.streamId);
  assert.deepEqual(cancel.meta, { cancelled: true });
  client.send({ type: FrameType.RESP, streamId: header.streamId, meta: { result: 'too late' } });
  const next = env.server.sendRequest('host.next');
  const nextFrame = await client.next();
  client.send({ type: FrameType.RESP, streamId: nextFrame.streamId, meta: { result: 'next' } });
  assert.equal(await next, 'next');
  client.close();
});

test('inbound deadlines cover incomplete uploads and abort pending handlers', async t => {
  let signal;
  const env = await fixture(t, { requestTimeoutMs: 50, onRequest: (_method, _params, context) => {
    signal = context.signal;
    return new Promise(() => {});
  } });
  const client = await authenticate(env.socketPath);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', streamed: true } });
  assert.equal((await client.next()).meta.code, 'IPC_TIMEOUT');
  assert.equal(signal, undefined);
  request(client, 2, 'wait');
  assert.equal((await client.next()).meta.code, 'IPC_TIMEOUT');
  assert.equal(signal.aborted, true);
  client.close();
});

test('connection replacement and explicit close reject pending calls and abort active handlers', async t => {
  let signal;
  const env = await fixture(t, { onRequest: (_method, _params, context) => { signal = context.signal; return new Promise(() => {}); } });
  const client = await authenticate(env.socketPath);
  request(client, 1, 'wait');
  const pending = env.server.sendRequest('host.wait');
  const rejected = assert.rejects(pending, hasCode('IPC_REPLACED'));
  await client.next();
  const replacement = await authenticate(env.socketPath);
  await rejected;
  await client.closed;
  assert.equal(signal.aborted, true);
  const second = env.server.sendRequest('host.wait');
  const secondRejected = assert.rejects(second, hasCode('IPC_CLOSED'));
  await replacement.next();
  await env.server.close();
  await secondRejected;
  assert.equal(env.server.isReady, false);
  await assert.rejects(env.server.sendRequest('host.wait'), hasCode('IPC_NOT_READY'));
});

test('16 MiB limits cover full sends and cumulative request/response chunks', async t => {
  let invoked = 0;
  const env = await fixture(t, { onRequest: () => { invoked++; return null; } });
  const client = await authenticate(env.socketPath);
  await assert.rejects(env.server.sendRequest('host.large', {}, Buffer.alloc(MAX_PAYLOAD_BYTES + 1)), hasCode('PAYLOAD_TOO_LARGE'));
  const eightMiB = Buffer.alloc(MAX_PAYLOAD_BYTES / 2);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', streamed: true } });
  client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: eightMiB });
  client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: eightMiB });
  client.send({ type: FrameType.STREAM_END, streamId: 1, payload: Buffer.from('x') });
  assert.equal((await client.next()).meta.code, 'PAYLOAD_TOO_LARGE');
  assert.equal(invoked, 0);
  const pending = env.server.sendRequest('host.large');
  const rejected = assert.rejects(pending, hasCode('PAYLOAD_TOO_LARGE'));
  const frame = await client.next();
  client.send({ type: FrameType.RESP, streamId: frame.streamId, meta: { streamed: true }, payload: eightMiB });
  client.send({ type: FrameType.STREAM_DATA, streamId: frame.streamId, payload: eightMiB });
  client.send({ type: FrameType.STREAM_END, streamId: frame.streamId, payload: Buffer.from('x') });
  await rejected;
  assert.deepEqual((await client.next()).meta, { cancelled: true });
  client.close();
});

test('oversized binary results and iterable output fail with stable errors', async t => {
  const env = await fixture(t, { onRequest: method => method === 'large'
    ? binaryResult(Buffer.alloc(MAX_PAYLOAD_BYTES + 1))
    : (async function* () { yield Buffer.alloc(MAX_PAYLOAD_BYTES); yield Buffer.from('x'); })()
  });
  const client = await authenticate(env.socketPath);
  request(client, 1, 'large');
  assert.equal((await client.next()).meta.code, 'PAYLOAD_TOO_LARGE');
  request(client, 2, 'stream');
  const result = await collectStream(client, 2);
  assert.equal(result.payload.length, MAX_PAYLOAD_BYTES);
  assert.equal(result.end.type, FrameType.ERR);
  assert.equal(result.end.meta.code, 'PAYLOAD_TOO_LARGE');
  client.close();
});

test('pending request limits reject overflow and release capacity after settlement', async t => {
  const env = await fixture(t);
  const client = await authenticate(env.socketPath);
  const waiting = Array.from({ length: 32 }, () => env.server.sendRequest('host.wait'));
  const settled = Promise.allSettled(waiting);
  const headers = [];
  for (let index = 0; index < waiting.length; index++) headers.push(await client.next());
  await assert.rejects(env.server.sendRequest('host.overflow'), hasCode('IPC_BUSY'));
  client.send({ type: FrameType.RESP, streamId: headers[0].streamId, meta: { result: null } });
  await waiting[0];
  const replacement = env.server.sendRequest('host.replacement');
  const replacementSettled = assert.rejects(replacement, hasCode('IPC_CLOSED'));
  assert.equal((await client.next()).meta.method, 'host.replacement');
  client.close();
  const results = await settled;
  assert.equal(results.filter(result => result.status === 'rejected' && result.reason.code === 'IPC_CLOSED').length, 31);
  await replacementSettled;
});

test('duplicate and high-half peer request IDs cannot dispatch handlers', async t => {
  let count = 0;
  const env = await fixture(t, { onRequest: () => { count++; return new Promise(() => {}); } });
  let client = await authenticate(env.socketPath);
  request(client, 0x80000001, 'forged');
  await client.closed;
  assert.equal(count, 0);
  client = await authenticate(env.socketPath);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'partial', streamed: true } });
  request(client, 1, 'duplicate');
  await client.closed;
  assert.equal(count, 0);
});

test('a request deadline releases blocked drain listeners while retaining the connection', async t => {
  const env = await fixture(t);
  const client = await authenticate(env.socketPath);
  client.socket.pause();
  const pending = env.server.sendRequest('host.blocked', {}, Buffer.alloc(MAX_PAYLOAD_BYTES), 30);
  await assert.rejects(pending, hasCode('IPC_TIMEOUT'));
  await nextTick();
  assert.equal(env.server.isReady, true);
  assert.equal(env.server.activeSocket.listenerCount('drain'), 0);
  client.close();
});

test('backpressure bounds queued events and close releases a blocked writer', async t => {
  let signal;
  let notifyStarted;
  const started = new Promise(resolve => { notifyStarted = resolve; });
  const env = await fixture(t, { onRequest: (_method, _params, context) => {
    signal = context.signal;
    notifyStarted();
    return binaryResult(Buffer.alloc(MAX_PAYLOAD_BYTES));
  } });
  const client = await authenticate(env.socketPath);
  client.socket.pause();
  request(client, 1, 'large');
  await started;
  let overloaded = false;
  for (let index = 0; index < 64; index++) {
    try { env.server.sendEvent('load', null, Buffer.alloc(1024 * 1024)); }
    catch (error) { assert.equal(error.code, 'IPC_BACKPRESSURE'); overloaded = true; break; }
  }
  assert.equal(overloaded, true);
  await env.server.close();
  assert.equal(signal.aborted, true);
  client.close();
});

test('event coalescing merges keyed text, flushes ordering boundaries and disposes timers', async () => {
  const sent = [];
  const sender = new CoalescedEventSender({ windowMs: 10, send: (...event) => sent.push(event) });
  sender.push('delta', { text: 'a', index: 1 }, 'stream');
  sender.push('delta', { text: 'b', index: 2 }, 'stream');
  sender.push('other', 'first', 'other');
  assert.equal(sender.pendingSize, 2);
  sender.push('raw', null, { rawPayload: Buffer.from('raw') });
  assert.deepEqual(sent, [['delta', { text: 'ab', index: 2 }], ['other', 'first'], ['raw', null, Buffer.from('raw')]]);
  sender.push('text', 'a', 'key');
  sender.push('text', 'b', 'key');
  await new Promise(resolve => setTimeout(resolve, 30));
  assert.deepEqual(sent.at(-1), ['text', 'ab']);
  sender.push('discard', 'discard', 'key');
  sender.dispose(false);
  assert.equal(sender.pendingSize, 0);
  assert.equal(sent.length, 4);
  sender.push('last', 'last', 'key');
  sender.dispose();
  assert.deepEqual(sent.at(-1), ['last', 'last']);
});

async function authenticateWindow(socketPath) {
  const client = await connect(socketPath);
  client.send({ type: FrameType.PING, streamId: 0, meta: { token: 'fixture-secret', window: STREAM_WINDOW_BYTES } });
  assert.deepEqual(await client.next(), { type: FrameType.PONG, streamId: 0,
    meta: { ok: true, window: STREAM_WINDOW_BYTES }, payload: Buffer.alloc(0) });
  return client;
}

test('negotiated response windows stop a slow consumer while host callbacks remain live', { timeout: 8000 }, async t => {
  let produced = 0;
  const blocked = deferred();
  const env = await fixture(t, { onRequest: method => {
    assert.equal(method, 'download');
    return (async function* () {
      for (let index = 0; index < 20; index++) {
        produced++;
        if (produced === 4) blocked.resolve();
        yield Buffer.alloc(DEFAULT_CHUNK_BYTES, index);
      }
      return { complete: true };
    })();
  } });
  const client = await authenticateWindow(env.socketPath);
  request(client, 1, 'download');
  const chunks = [];
  const firstWindow = [];
  for (let index = 0; index < 3; index++) {
    const frame = await client.next();
    assert.equal(frame.type, FrameType.STREAM_DATA);
    assert.deepEqual(frame.payload, Buffer.alloc(DEFAULT_CHUNK_BYTES, index));
    firstWindow.push(frame);
    chunks.push(frame.payload);
  }
  await blocked.promise;
  const callback = env.server.sendRequest('host.app.info');
  const host = await client.next();
  assert.equal(host.type, FrameType.REQ);
  assert.ok(host.streamId >= 0x80000001);
  assert.equal(produced, 4);
  assert.equal(client.reader.length, 0);
  client.send({ type: FrameType.RESP, streamId: host.streamId, meta: { result: 'host' } });
  assert.equal(await callback, 'host');
  for (const frame of firstWindow) client.send({ type: FrameType.WINDOW_UPDATE, streamId: 1, meta: { bytes: frameCost(frame) } });
  for (let index = 3; index < 20; index++) {
    const frame = await client.next();
    assert.equal(frame.type, FrameType.STREAM_DATA);
    assert.deepEqual(frame.payload, Buffer.alloc(DEFAULT_CHUNK_BYTES, index));
    chunks.push(frame.payload);
    await nextTick();
    client.send({ type: FrameType.WINDOW_UPDATE, streamId: 1, meta: { bytes: frameCost(frame) } });
  }
  const end = await client.next();
  assert.equal(end.type, FrameType.STREAM_END);
  assert.deepEqual(end.meta, { ok: true, result: { complete: true } });
  assert.equal(Buffer.concat(chunks).length, 20 * DEFAULT_CHUNK_BYTES);
  assert.equal(produced, 20);
  assert.deepEqual(env.errors, []);
  client.close();
});

test('streaming uploads cross real windows, acknowledge only consumed chunks and preserve every byte', { timeout: 8000 }, async t => {
  const started = deferred();
  const consume = deferred();
  const env = await fixture(t, { onRequest: async (_method, _params, context) => {
    assert.equal(context.payload.length, 0);
    assert.ok(context.payloadStream);
    started.resolve();
    await consume.promise;
    let index = 0;
    let bytes = 0;
    for await (const chunk of context.payloadStream) {
      assert.deepEqual(chunk, Buffer.alloc(DEFAULT_CHUNK_BYTES, index));
      index++;
      bytes += chunk.length;
      await nextTick();
    }
    return { chunks: index, bytes };
  } });
  const client = await authenticateWindow(env.socketPath);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', params: {}, upload: true } });
  await started.promise;
  for (let index = 0; index < 3; index++) client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: Buffer.alloc(DEFAULT_CHUNK_BYTES, index) });
  const host = env.server.sendRequest('host.app.info');
  const barrier = await client.next();
  assert.equal(barrier.type, FrameType.REQ);
  assert.equal(client.reader.length, 0);
  client.send({ type: FrameType.RESP, streamId: barrier.streamId, meta: { result: 'barrier' } });
  assert.equal(await host, 'barrier');
  consume.resolve();
  for (let index = 0; index < 3; index++) {
    const update = await client.next();
    assert.equal(update.type, FrameType.WINDOW_UPDATE);
    assert.deepEqual(update.meta, { bytes: DEFAULT_CHUNK_BYTES + IPC_HEADER_BYTES });
  }
  for (let index = 3; index < 20; index++) {
    client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: Buffer.alloc(DEFAULT_CHUNK_BYTES, index) });
    const update = await client.next();
    assert.equal(update.type, FrameType.WINDOW_UPDATE);
    assert.equal(update.meta.bytes, DEFAULT_CHUNK_BYTES + IPC_HEADER_BYTES);
  }
  client.send({ type: FrameType.STREAM_END, streamId: 1 });
  assert.deepEqual((await client.next()).meta.result, { chunks: 20, bytes: 20 * DEFAULT_CHUNK_BYTES });
  assert.deepEqual(env.errors, []);
  client.close();
});

test('upload EOF received without iterator EOF consumption cannot become a successful reply', { timeout: 5000 }, async t => {
  const returned = deferred();
  const finish = deferred();
  const env = await fixture(t, { onRequest: async (_method, _params, context) => {
    assert.ok(context.payloadStream);
    returned.resolve();
    await finish.promise;
    return { unsafeSuccess: true };
  } });
  const client = await authenticateWindow(env.socketPath);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', upload: true } });
  await returned.promise;
  client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: Buffer.alloc(DEFAULT_CHUNK_BYTES, 0xab) });
  client.send({ type: FrameType.STREAM_END, streamId: 1 });
  const host = env.server.sendRequest('host.barrier');
  const barrier = await client.next();
  assert.equal(barrier.type, FrameType.REQ);
  client.send({ type: FrameType.RESP, streamId: barrier.streamId, meta: { result: true } });
  await host;
  finish.resolve();
  const response = await client.next();
  assert.equal(response.type, FrameType.ERR);
  assert.equal(response.meta.code, 'UPLOAD_INCOMPLETE');
  assert.equal(response.meta.result, undefined);
  client.close();
});

test('windowed cancellation returns the iterator once without waiting for further credit', { timeout: 5000 }, async t => {
  const blocked = deferred();
  const cleaned = deferred();
  let returns = 0;
  let signal;
  let count = 0;
  const env = await fixture(t, { onRequest: (_method, _params, context) => {
    signal = context.signal;
    return { [Symbol.asyncIterator]: () => ({
      next: async () => {
        if (++count === 4) blocked.resolve();
        return { done: false, value: Buffer.alloc(DEFAULT_CHUNK_BYTES) };
      },
      return: async () => { returns++; cleaned.resolve(); return { done: true }; }
    }) };
  } });
  const client = await authenticateWindow(env.socketPath);
  request(client, 1, 'stream');
  for (let index = 0; index < 3; index++) assert.equal((await client.next()).type, FrameType.STREAM_DATA);
  await blocked.promise;
  client.send({ type: FrameType.STREAM_END, streamId: 1, meta: { cancelled: true } });
  assert.deepEqual((await client.next()).meta, { cancelled: true });
  await cleaned.promise;
  assert.equal(signal.aborted, true);
  assert.equal(returns, 1);
  assert.equal(count, 4);
  client.close();
  await env.server.close();
  assert.equal(returns, 1);
});

test('streaming upload requires negotiation and rejects receive-window overrun before a success result', { timeout: 5000 }, async t => {
  let calls = 0;
  let signal;
  const env = await fixture(t, { onRequest: (_method, _params, context) => {
    calls++;
    signal = context.signal;
    return new Promise(() => {});
  } });
  const legacy = await authenticate(env.socketPath);
  legacy.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', upload: true } });
  await legacy.closed;
  assert.equal(calls, 0);
  const client = await authenticateWindow(env.socketPath);
  client.send({ type: FrameType.REQ, streamId: 1, meta: { method: 'upload', upload: true } });
  for (let index = 0; index < 4; index++) client.send({ type: FrameType.STREAM_DATA, streamId: 1, payload: Buffer.alloc(DEFAULT_CHUNK_BYTES) });
  const response = await client.next();
  assert.equal(response.type, FrameType.ERR);
  assert.equal(response.meta.code, 'IPC_BACKPRESSURE');
  assert.equal(signal.aborted, true);
  assert.equal(calls, 1);
  client.close();
});

test('window updates reject wrong types, raw bytes and excess credit', { timeout: 5000 }, async t => {
  const env = await fixture(t, { onRequest: () => new Promise(() => {}) });
  for (const update of [
    { meta: { bytes: '1' } }, { meta: { bytes: 0 } }, { meta: { bytes: 1 } },
    { meta: { bytes: 4096 }, payload: Buffer.from('raw') }
  ]) {
    const client = await authenticateWindow(env.socketPath);
    request(client, 1, 'wait');
    client.send({ type: FrameType.WINDOW_UPDATE, streamId: 1, ...update });
    await client.closed;
    assert.equal(env.server.isReady, false);
  }
});

test('closing a non-cooperative iterator reports cleanup UNKNOWN and rejects repeated close', { timeout: 5000 }, async t => {
  const started = deferred();
  const env = await fixture(t, { requestTimeoutMs: 50, onRequest: () => ({
    [Symbol.asyncIterator]: () => ({
      next: () => { started.resolve(); return new Promise(() => {}); },
      return: () => new Promise(() => {})
    })
  }) }, 'IPC_CLEANUP_UNKNOWN');
  const client = await authenticateWindow(env.socketPath);
  request(client, 1, 'blocked');
  await started.promise;
  await assert.rejects(env.server.close(), hasCode('IPC_CLEANUP_UNKNOWN'));
  await assert.rejects(env.server.close(), hasCode('IPC_CLEANUP_UNKNOWN'));
  assert.equal(env.server.isReady, false);
  client.close();
});

function spawnPlugin(t, env = {}) {
  const socketDir = fs.mkdtempSync(path.join(os.tmpdir(), 'ajiu-sdk-'));
  const socketPath = path.join(socketDir, 'plugin.sock');
  const script = `
    ${env.delayReady ? `const net = require('node:net'); const originalEmit = net.Server.prototype.emit;
      net.Server.prototype.emit = function(name, ...args) {
        if (name === 'listening') { setTimeout(() => originalEmit.call(this, name, ...args), 100); return true; }
        return originalEmit.call(this, name, ...args);
      };` : ''}
    const sdk = require(${JSON.stringify(path.resolve(__dirname, '../dist/index.js'))});
    sdk.definePlugin({ handlers: {
      echo: (args, context) => ({ args, binary: !!context, raw: context ? context.payload.toString() : '' }),
      callback: async () => { try { return await sdk.hostCall('host.app.info'); } catch (error) { return { code: error.code }; } },
      permission: async args => sdk.permissions.request({ sessionId: 's', requestId: 'request', title: 'Confirm', description: 'Confirm', operation: { kind: 'test' }, timeoutMs: args.timeoutMs }),
      cancelPermission: async () => sdk.permissions.cancel('request'),
      event: () => { sdk.emit('tick', { count: 1 }); return null; },
      rawEvent: () => { sdk.emit('raw', null, Buffer.from('raw')); return null; },
      defaultCoalescer: () => sdk.createEventCoalescer(),
      'approval.resolve': () => ({ unsafe: true })
    }});
    ${env.probe ? `setTimeout(async () => {
      let code;
      try { await sdk.hostCall('host.app.info'); code = 'UNEXPECTED_SUCCESS'; } catch (error) { code = error.code; }
      let eventCode;
      try { sdk.emit('test.probe'); } catch (error) { eventCode = error.code; }
      process.stdout.write(JSON.stringify({ jsonrpc: '2.0', method: 'fixture.probe', params: { code, eventCode } }) + '\\n');
    }, ${env.probeDelay ?? 80});` : ''}
  `;
  const childEnv = { ...process.env };
  delete childEnv.AICODE_IPC_SOCKET;
  delete childEnv.AICODE_IPC_TOKEN;
  if (env.binary) {
    childEnv.AICODE_IPC_SOCKET = socketPath;
    childEnv.AICODE_IPC_TOKEN = 'child-secret';
  }
  const child = spawn(process.execPath, ['-e', script], { env: childEnv, stdio: ['pipe', 'pipe', 'pipe'] });
  let stderr = '';
  let buffer = '';
  const reader = queueReader(child.stdout, 'data', data => {
    buffer += data.toString();
    const lines = buffer.split('\n');
    buffer = lines.pop();
    return lines.filter(Boolean).map(line => JSON.parse(line));
  });
  child.stderr.on('data', data => { stderr += data.toString(); });
  const exited = new Promise(resolve => child.once('exit', code => { reader.close(); resolve(code); }));
  t.after(async () => {
    if (child.exitCode === null) child.kill();
    await exited;
    fs.rmSync(socketDir, { recursive: true, force: true });
  });
  return { child, reader, socketPath, exited, stderr: () => stderr,
    send: value => child.stdin.write(JSON.stringify({ jsonrpc: '2.0', ...value }) + '\n') };
}

test('definePlugin stays NDJSON without declaration and rejects every unsupported handler method', async t => {
  const env = spawnPlugin(t);
  for (const [index, method] of ['tool.invoke', 'hook.invoke', 'ui.invoke', 'backend.invoke', 'workflow.invoke', 'sessions.invoke'].entries()) {
    env.send({ id: index, method, params: { handler: 'echo', args: { text: method } } });
    assert.deepEqual(await env.reader.next(), { jsonrpc: '2.0', id: index, result: { args: { text: method }, binary: false, raw: '' } });
  }
  for (const method of ['approval.resolve', 'executionBackend.invoke', 'echo']) {
    env.send({ id: method, method, params: { handler: 'approval.resolve' } });
    assert.equal((await env.reader.next()).error.code, 'METHOD_UNKNOWN');
  }
  env.send({ id: 10, method: 'tool.invoke', params: { handler: 'toString' } });
  assert.equal((await env.reader.next()).error.code, 'HANDLER_NOT_FOUND');
  env.send({ id: 11, method: 'tool.invoke', params: { handler: 'echo', args: [] } });
  assert.equal((await env.reader.next()).error.code, 'PARAM_INVALID');
  env.send({ id: 12, method: 'tool.invoke', params: { handler: 'rawEvent' } });
  assert.deepEqual((await env.reader.next()).error, {
    code: 'METHOD_NOT_SUPPORTED', message: 'The current host does not support generic plugin page events'
  });
  assert.equal(env.reader.length, 0);
  env.child.stdin.end();
  assert.equal(await env.exited, 0);
});

test('high-level emit and default coalescing reject on NDJSON and UDS without writing events', async t => {
  for (const binary of [false, true]) {
    const env = spawnPlugin(t, { binary });
    let client;
    if (binary) {
      await env.reader.next();
      client = await authenticate(env.socketPath, 'child-secret');
    }
    let id = 1;
    for (const handler of ['event', 'rawEvent', 'defaultCoalescer']) {
      if (client) request(client, id, 'tool.invoke', { handler });
      else env.send({ id, method: 'tool.invoke', params: { handler } });
      const reply = client ? await client.next() : await env.reader.next();
      if (client) {
        assert.equal(reply.type, FrameType.ERR);
        assert.equal(reply.streamId, id);
        assert.deepEqual(reply.meta, {
          code: 'METHOD_NOT_SUPPORTED', message: 'The current host does not support generic plugin page events'
        });
      } else assert.deepEqual(reply, {
        jsonrpc: '2.0', id,
        error: { code: 'METHOD_NOT_SUPPORTED', message: 'The current host does not support generic plugin page events' }
      });
      id++;
    }
    if (client) request(client, id, 'tool.invoke', { handler: 'echo' });
    else env.send({ id, method: 'tool.invoke', params: { handler: 'echo' } });
    const barrier = client ? await client.next() : await env.reader.next();
    assert.equal(client ? barrier.streamId : barrier.id, id);
    assert.equal(client ? barrier.type : barrier.error, client ? FrameType.RESP : undefined);
    if (client) assert.equal(client.reader.length, 0);
    assert.equal(env.reader.length, 0);
    client?.close();
    env.child.stdin.end();
    assert.equal(await env.exited, 0);
  }
});

test('definePlugin advertises only after listen, applies the same binary method boundary and never replays failed callbacks', async t => {
  const env = spawnPlugin(t, { binary: true });
  const ready = await env.reader.next();
  assert.deepEqual(ready, { jsonrpc: '2.0', method: 'ipc.ready', params: { socket: env.socketPath } });
  assert.equal(fs.statSync(env.socketPath).isSocket(), true);
  const client = await authenticate(env.socketPath, 'child-secret');
  request(client, 1, 'tool.invoke', { handler: 'echo', args: { x: 1 } }, Buffer.from('bytes'));
  assert.deepEqual((await client.next()).meta.result, { args: { x: 1 }, binary: true, raw: 'bytes' });
  request(client, 2, 'approval.resolve', { handler: 'approval.resolve' });
  assert.equal((await client.next()).meta.code, 'METHOD_UNKNOWN');
  request(client, 3, 'executionBackend.invoke', { handler: 'echo' });
  assert.equal((await client.next()).meta.code, 'METHOD_UNKNOWN');
  for (const [offset, method] of ['backend.invoke', 'workflow.invoke', 'sessions.invoke'].entries()) {
    request(client, 20 + offset, method, { handler: 'echo', args: { method } });
    assert.deepEqual((await client.next()).meta.result, { args: { method }, binary: true, raw: '' });
  }
  request(client, 4, 'tool.invoke', { handler: 'callback' });
  const callback = await client.next();
  assert.equal(callback.type, FrameType.REQ);
  assert.ok(callback.streamId >= 0x80000001);
  assert.equal(callback.meta.method, 'host.app.info');
  client.close();
  await client.closed;
  env.send({ id: 5, method: 'tool.invoke', params: { handler: 'callback' } });
  const afterClose = await env.reader.next();
  assert.equal(afterClose.id, 5);
  assert.equal(afterClose.result.code, 'IPC_NOT_READY');
  env.send({ id: 6, method: 'tool.invoke', params: { handler: 'echo' } });
  assert.equal((await env.reader.next()).id, 6);
  assert.equal(env.reader.length, 0);
  assert.equal(env.stderr().includes('child-secret'), false);
  env.child.stdin.end();
  assert.equal(await env.exited, 0);
});

test('advertised binary mode cannot fall back to stdout after bad authentication or auth timeout', { timeout: 8000 }, async t => {
  for (const fail of ['token', 'timeout']) {
    const env = spawnPlugin(t, { binary: true, probe: true, probeDelay: fail === 'timeout' ? 5300 : 150 });
    await env.reader.next();
    const client = await connect(env.socketPath);
    if (fail === 'token') client.send({ type: FrameType.PING, streamId: 0, meta: { token: 'wrong' } });
    await client.closed;
    env.send({ id: 10, method: 'tool.invoke', params: { handler: 'callback' } });
    const outputs = [await env.reader.next(), await env.reader.next()];
    const reply = outputs.find(message => message.id === 10);
    const probe = outputs.find(message => message.method === 'fixture.probe');
    assert.equal(reply?.error.code, 'IPC_NOT_READY');
    assert.ok(probe);
    assert.deepEqual(probe.params, { code: 'IPC_NOT_READY', eventCode: 'METHOD_NOT_SUPPORTED' });
    assert.equal(outputs.some(message => message.method?.startsWith('host.')), false);
    assert.equal(env.reader.length, 0);
    env.child.stdin.end();
    assert.equal(await env.exited, 0);
  }
});

test('a first valid stdio invocation confirms legacy mode before authentication', async t => {
  const env = spawnPlugin(t, { binary: true, delayReady: true });
  env.send({ id: 1, method: 'tool.invoke', params: { handler: 'callback' } });
  const callback = await env.reader.next();
  assert.equal(callback.method, 'host.app.info');
  env.send({ id: callback.id, result: { versionName: 'stdio' } });
  assert.deepEqual(await env.reader.next(), { jsonrpc: '2.0', id: 1, result: { versionName: 'stdio' } });
  env.send({ id: 2, method: 'tool.invoke', params: { handler: 'callback' } });
  const second = await env.reader.next();
  assert.equal(second.method, 'host.app.info');
  env.send({ id: second.id, result: null });
  assert.equal((await env.reader.next()).id, 2);
  env.child.stdin.end();
  assert.equal(await env.exited, 0);
});

test('definePlugin binary permissions preserve native decision and cancel APIs', async t => {
  const env = spawnPlugin(t, { binary: true });
  await env.reader.next();
  const client = await authenticate(env.socketPath, 'child-secret');
  request(client, 1, 'tool.invoke', { handler: 'permission', args: { timeoutMs: 600000 } });
  const permission = await client.next();
  assert.equal(permission.meta.method, 'host.permissions.request');
  assert.equal(permission.meta.params.timeoutMs, 600000);
  request(client, 2, 'ui.invoke', { handler: 'cancelPermission' });
  const cancellation = await client.next();
  assert.equal(cancellation.meta.method, 'host.permissions.cancel');
  assert.deepEqual(cancellation.meta.params, { requestId: 'request' });
  client.send({ type: FrameType.RESP, streamId: cancellation.streamId, meta: { result: { cancelled: true } } });
  const cancelled = await client.next();
  assert.equal(cancelled.streamId, 2);
  assert.deepEqual(cancelled.meta.result, { cancelled: true });
  client.send({ type: FrameType.RESP, streamId: permission.streamId, meta: { result: { decision: 'deny' } } });
  const response = await client.next();
  assert.equal(response.streamId, 1);
  assert.deepEqual(response.meta.result, { decision: 'deny' });
  client.close();
  env.child.stdin.end();
  assert.equal(await env.exited, 0);
});
