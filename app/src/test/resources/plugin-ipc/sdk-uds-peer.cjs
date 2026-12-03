'use strict';

const assert = require('node:assert/strict');
const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');

const [repoArgument, ownedArgument] = process.argv.slice(2);
assert(repoArgument && ownedArgument, 'Repository and owned fixture directory are required');
const repo = fs.realpathSync(repoArgument);
const owned = fs.realpathSync(ownedArgument);
assert(fs.lstatSync(ownedArgument).isDirectory(), 'Expected an owned directory');
assert(!fs.lstatSync(ownedArgument).isSymbolicLink(), 'Owned directory must not be a symlink');

const { PluginIpcServer, binaryResult, DEFAULT_CHUNK_BYTES } = require(path.join(repo, 'plugins/sdk/dist/index.js'));
assert.equal(typeof PluginIpcServer, 'function', 'Build the real SDK before running the fixture');
const token = crypto.randomBytes(32).toString('hex');
const rejectedToken = crypto.randomBytes(32).toString('hex');
fs.writeFileSync(path.join(owned, 'token'), token, { mode: 0o600, flag: 'wx' });
fs.writeFileSync(path.join(owned, 'rejected-token'), rejectedToken, { mode: 0o600, flag: 'wx' });

const counts = {
  ready: 0,
  closed: 0,
  methods: {},
  callbacks: 0,
  pendingStarted: 0,
  pendingAborted: 0,
  streamStarted: 0,
  streamYielded: 0,
  streamAborted: 0,
  streamReturned: 0,
  events: [],
  errors: []
};
const report = (type, extra = {}) => process.stdout.write(JSON.stringify({ type, ...extra }) + '\n');
const digest = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
const snapshot = () => JSON.parse(JSON.stringify(counts));
const tick = () => new Promise(resolve => setImmediate(resolve));

async function holdUntilAborted(context) {
  counts.pendingStarted++;
  report('waiting', { count: counts.pendingStarted });
  await new Promise(resolve => {
    const aborted = () => {
      counts.pendingAborted++;
      report('pending-aborted', { count: counts.pendingAborted });
      resolve();
    };
    if (context.signal.aborted) aborted();
    else context.signal.addEventListener('abort', aborted, { once: true });
  });
  return { completedAfterAbort: true };
}

async function* cancellableStream(context) {
  counts.streamStarted++;
  let resolveAbort;
  const aborted = new Promise(resolve => { resolveAbort = resolve; });
  const onAbort = () => {
    counts.streamAborted++;
    report('stream-aborted', { count: counts.streamAborted });
    resolveAbort();
  };
  context.signal.addEventListener('abort', onAbort, { once: true });
  try {
    counts.streamYielded++;
    yield { meta: { index: 0 }, payload: Buffer.from('first-真实-chunk', 'utf8') };
    if (!context.signal.aborted) await aborted;
  } finally {
    context.signal.removeEventListener('abort', onAbort);
    counts.streamReturned++;
    report('stream-returned', { count: counts.streamReturned });
  }
}

const server = new PluginIpcServer({
  socketPath: path.join(owned, 's'),
  token,
  chunkBytes: DEFAULT_CHUNK_BYTES,
  requestTimeoutMs: 20_000,
  authTimeoutMs: 3_000,
  onReady() { counts.ready++; report('authenticated', { count: counts.ready }); },
  onClose() { counts.closed++; report('disconnected', { count: counts.closed }); },
  onError(error) {
    if (counts.errors.length < 32) counts.errors.push(typeof error.code === 'string' ? error.code : 'IO_ERROR');
  },
  onEvent(name, payload, rawPayload) {
    counts.events.push({ name, payload, bytes: rawPayload.length, sha256: digest(rawPayload) });
    report('event-received', { count: counts.events.length });
  },
  async onRequest(method, params, context) {
    counts.methods[method] = (counts.methods[method] || 0) + 1;
    switch (method) {
      case 'fixture.json':
        return { params, streamId: context.streamId };
      case 'fixture.largeJson':
        return { text: '测'.repeat(60_000), nested: { value: '完整 JSON' } };
      case 'fixture.binary':
        return binaryResult(context.payload, { bytes: context.payload.length, sha256: digest(context.payload) });
      case 'fixture.reverseJson': {
        counts.callbacks++;
        const answer = await server.sendRequest('host.fixture.json', params, undefined, 8_000);
        return { callback: answer };
      }
      case 'fixture.reverseBinary': {
        counts.callbacks++;
        const answer = await server.sendRequest('host.fixture.binary', params, context.payload, 8_000);
        assert(answer && answer.payload instanceof Uint8Array, 'Host must return a binary result');
        return binaryResult(answer.payload, { hostMeta: answer.meta, bytes: answer.payload.length });
      }
      case 'fixture.event': {
        server.sendEvent('fixture.event', { text: 'SDK 事件', sequence: 7, nested: { ok: true } }, Buffer.from([0, 255, 1, 128]));
        return { emitted: true };
      }
      case 'fixture.wait':
        return holdUntilAborted(context);
      case 'fixture.stream':
        return cancellableStream(context);
      default: {
        const error = new Error('Unknown fixture method');
        error.code = 'FIXTURE_UNKNOWN';
        throw error;
      }
    }
  }
});

let stopping;
let input;
function stop() {
  if (!stopping) {
    stopping = (async () => {
      await server.close();
      await tick();
      report('stopped', { counts: snapshot() });
      input?.close();
      process.stdin.destroy();
    })();
  }
  return stopping;
}

async function main() {
  await server.start();
  report('listening', { chunkBytes: DEFAULT_CHUNK_BYTES });
  input = readline.createInterface({ input: process.stdin, crlfDelay: Infinity });
  let commands = Promise.resolve();
  input.on('line', line => {
    commands = commands.then(async () => {
      const command = JSON.parse(line).command;
      if (command === 'snapshot') report('snapshot', { counts: snapshot() });
      else if (command === 'exit') await stop();
      else throw new Error('Unknown control command');
    }).catch(async () => {
      process.exitCode = 1;
      report('fatal', { code: 'FIXTURE_CONTROL_FAILED' });
      await stop();
    });
  });
  input.on('close', () => { void stop(); });
  process.once('SIGTERM', () => { void stop(); });
  process.once('SIGINT', () => { void stop(); });
}

main().catch(async () => {
  process.exitCode = 1;
  report('fatal', { code: 'FIXTURE_START_FAILED' });
  await stop();
});
