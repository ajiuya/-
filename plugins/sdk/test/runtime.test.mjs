import assert from 'node:assert/strict';
import { createRequire, isBuiltin } from 'node:module';
import { EventEmitter } from 'node:events';
import test from 'node:test';
import vm from 'node:vm';
import { buildSync } from 'esbuild';

const require = createRequire(import.meta.url);
const { text: source } = buildSync({
  entryPoints: [new URL('../src/index.ts', import.meta.url).pathname],
  bundle: true, platform: 'node', format: 'cjs', write: false, logLevel: 'silent'
}).outputFiles[0];

function sdkFixture() {
  const messages = [];
  const module = { exports: {} };
  const readline = new EventEmitter();
  vm.runInNewContext(source, {
    exports: module.exports, module,
    require(name) {
      if (name === 'node:readline') return { createInterface: () => readline };
      return require(name);
    },
    process: { env: {}, stdin: {}, stdout: { write: line => messages.push(JSON.parse(line)) }, stderr: { write() {} } },
    AbortController, Buffer, Uint8Array, setTimeout, clearTimeout, setImmediate
  });
  const sdk = module.exports;
  sdk.definePlugin({ handlers: { echo: args => args } });
  return {
    sdk, messages,
    receive: value => readline.emit('line', JSON.stringify({ jsonrpc: '2.0', ...value })),
    close: () => readline.emit('close')
  };
}

test('native confirmation uses JSON-RPC request/cancel and never fabricates the host decision', async () => {
  const env = sdkFixture();
  const params = { sessionId: 's', requestId: 'ticket', title: 'Confirm', description: 'A test only', operation: { kind: 'demo' } };
  const waiting = env.sdk.permissions.request(params);
  const request = env.messages.at(-1);
  assert.deepEqual(request, { jsonrpc: '2.0', id: 'host-1', method: 'host.permissions.request', params });
  let settled = false;
  waiting.then(() => { settled = true; });
  await Promise.resolve();
  assert.equal(settled, false);
  const cancelling = env.sdk.permissions.cancel('ticket');
  const cancel = env.messages.at(-1);
  assert.equal(cancel.method, 'host.permissions.cancel');
  env.receive({ id: cancel.id, result: { cancelled: true } });
  env.receive({ id: request.id, result: { decision: 'cancel' } });
  assert.equal((await cancelling).cancelled, true);
  assert.equal((await waiting).decision, 'cancel');
});

test('workspace helpers preserve declared backend identity and propagate capture rejection without replay', async () => {
  const env = sdkFixture();
  try {
    const items = [{ id: 'project', name: 'Project', path: '/project', capabilities: { git: false } }];
    for (const [index, [method, params]] of [
      ['upsert', { backendId: 'community.demo:remote', workspaces: items }],
      ['set', { backendId: 'community.demo:remote', workspaces: [] }],
      ['remove', { backendId: 'community.demo:remote', workspaceIds: ['project'] }]
    ].entries()) {
      const waiting = env.sdk.workspaces[method](params);
      const request = env.messages.at(-1);
      assert.deepEqual(request, { jsonrpc: '2.0', id: 'host-' + (index + 1), method: 'host.workspaces.' + method, params });
      env.receive({ id: request.id, result: { ok: true, count: 1 } });
      assert.deepEqual(JSON.parse(JSON.stringify(await waiting)), { ok: true, count: 1 });
    }
    const rejected = env.sdk.workspaces.upsert({ backendId: 'other.plugin:remote', workspaces: items });
    const request = env.messages.at(-1);
    assert.equal(request.params.backendId, 'other.plugin:remote');
    env.receive({ id: request.id, error: { code: 'FORBIDDEN', message: 'Wrong plugin capture' } });
    await assert.rejects(rejected, error => error.code === 'FORBIDDEN');
    assert.equal(env.messages.length, 4);
  } finally { env.close(); }
});

test('external session helpers retain source identity and the caller revision on every host request', async () => {
  const env = sdkFixture();
  const calls = [
    ['replaceAll', { sessions: [{ sessionId: 's', backendInstanceId: 'backend-ref', workspaceId: 'workspace-ref' }] }],
    ['upsert', { sessions: [{ sessionId: 's', title: 'Updated' }] }],
    ['setLoading', { loading: true }],
    ['setError', { error: null }],
    ['setThinking', { sessionId: 's', visible: true, text: 'Waiting' }],
    ['remove', { sessionIds: ['s'] }]
  ];
  try {
    for (const [revision, [method, values]] of calls.entries()) {
      const params = { sourceId: 'declared-source', revision, ...values };
      const waiting = env.sdk.sessions[method](params);
      const request = env.messages.at(-1);
      assert.deepEqual(request, { jsonrpc: '2.0', id: 'host-' + (revision + 1), method: 'host.sessions.' + method, params });
      env.receive({ id: request.id, result: { ok: true } });
      assert.equal((await waiting).ok, true);
    }
    const rejected = env.sdk.sessions.upsert({ sourceId: 'another-source', revision: 0, sessions: [] });
    const request = env.messages.at(-1);
    assert.equal(request.params.sourceId, 'another-source');
    env.receive({ id: request.id, error: { code: 'SESSION_SOURCE_NOT_FOUND', message: 'Source not declared by this plugin' } });
    await assert.rejects(rejected, error => error.code === 'SESSION_SOURCE_NOT_FOUND');
    assert.equal(env.messages.length, 7);
  } finally { env.close(); }
});

test('workflow event helper uses its bound envelope and propagates host stale-turn rejection', async () => {
  const env = sdkFixture();
  try {
    const params = { turnId: 'turn', sessionId: 'external-session', sourceKey: 'community.demo:source', sequence: 0, event: { type: 'assistant.delta', text: 'Hello' } };
    const waiting = env.sdk.workflow.emit(params);
    const request = env.messages.at(-1);
    assert.deepEqual(request, { jsonrpc: '2.0', id: 'host-1', method: 'host.workflow.emit', params });
    env.receive({ id: request.id, result: { ok: true } });
    assert.equal((await waiting).ok, true);
    const rejected = env.sdk.workflow.emit({ ...params, event: { type: 'completed' }, sequence: 1 });
    env.receive({ id: env.messages.at(-1).id, error: { code: 'WORKFLOW_FORBIDDEN', message: 'Wrong invocation' } });
    await assert.rejects(rejected, error => error.code === 'WORKFLOW_FORBIDDEN');
    assert.equal(env.messages.length, 2);
    assert.equal(env.messages.some(message => message.method === 'plugin.event'), false);
  } finally { env.close(); }
});

test('tool.invoke and ui.invoke dispatch unchanged while unknown methods remain errors', async () => {
  const env = sdkFixture();
  for (const [id, method] of [[1, 'tool.invoke'], [2, 'ui.invoke']]) {
    env.receive({ id, method, params: { handler: 'echo', args: { text: method } } });
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(env.messages.at(-1), { jsonrpc: '2.0', id, result: { text: method } });
  }
  env.receive({ id: 3, method: 'approval.resolve', params: { handler: 'echo' } });
  assert.equal(env.messages.at(-1).error.code, 'METHOD_UNKNOWN');
});

test('three-axis methods dispatch only declared handlers and retain argument validation', async () => {
  const env = sdkFixture();
  for (const [index, method] of ['backend.invoke', 'workflow.invoke', 'sessions.invoke', 'hook.invoke'].entries()) {
    const id = 'axis-' + index;
    env.receive({ id, method, params: { handler: 'echo', args: { request: method } } });
    await new Promise(resolve => setImmediate(resolve));
    assert.deepEqual(env.messages.at(-1), { jsonrpc: '2.0', id, result: { request: method } });
    env.receive({ id: id + '-missing', method, params: { handler: 'toString', args: {} } });
    assert.equal(env.messages.at(-1).error.code, 'HANDLER_NOT_FOUND');
    for (const args of [[], false, 'invalid']) {
      env.receive({ id: id + '-invalid', method, params: { handler: 'echo', args } });
      assert.equal(env.messages.at(-1).error.code, 'PARAM_INVALID');
    }
  }
  for (const method of ['backend.call', 'workflow.emit', 'sessions.replaceAll']) {
    env.receive({ id: method, method, params: { handler: 'echo', args: {} } });
    assert.equal(env.messages.at(-1).error.code, 'METHOD_UNKNOWN');
  }
  env.close();
});

test('unsupported page events and the default coalescer fail without writing stdout', () => {
  const env = sdkFixture();
  const rejected = error => error instanceof env.sdk.IpcError && error.code === 'METHOD_NOT_SUPPORTED' &&
    error.message === 'The current host does not support generic plugin page events';
  for (const invoke of [
    () => env.sdk.emit('tick', { count: 1 }),
    () => env.sdk.emit('raw', null, Buffer.from('raw')),
    () => env.sdk.createEventCoalescer(),
    () => env.sdk.createEventCoalescer({ windowMs: 16 })
  ]) {
    assert.throws(invoke, rejected);
    assert.deepEqual(env.messages, []);
  }
  env.close();
  assert.throws(() => env.sdk.emit('closed'), rejected);
  assert.deepEqual(env.messages, []);
});

test('a custom coalescer send function retains explicit protocol event delivery', () => {
  const env = sdkFixture();
  const sent = [];
  const sender = env.sdk.createEventCoalescer({ windowMs: 16, send: (...event) => sent.push(event) });
  sender.push('delta', 'a', 'stream');
  sender.push('delta', 'b', 'stream');
  assert.equal(sender.pendingSize, 1);
  assert.deepEqual(sent, []);
  sender.flush();
  assert.deepEqual(sent, [['delta', 'ab']]);
  sender.push('raw', null, { rawPayload: Buffer.from('raw') });
  assert.deepEqual(sent.at(-1), ['raw', null, Buffer.from('raw')]);
  sender.dispose();
  assert.deepEqual(env.messages, []);
});

function sampleFixture(name, { modules = {}, onHostCall } = {}) {
  const entry = new URL(`../../samples/${name}/src/index.ts`, import.meta.url).pathname;
  const { text } = buildSync({
    entryPoints: [entry], bundle: true, platform: 'node', format: 'cjs', target: 'node18',
    write: false, logLevel: 'silent', alias: { '@jieapi/plugin-sdk': new URL('../src/index.ts', import.meta.url).pathname }
  }).outputFiles[0];
  const readline = new EventEmitter();
  const processEvents = new EventEmitter();
  const messages = [];
  const hostCalls = [];
  const pending = new Map();
  let seq = 0;
  const receive = message => readline.emit('line', JSON.stringify({ jsonrpc: '2.0', ...message }));
  vm.runInNewContext(text, {
    require(name) {
      if (name === 'node:readline') return { createInterface: () => readline };
      const key = name.replace(/^node:/, '');
      if (Object.prototype.hasOwnProperty.call(modules, key)) return modules[key];
      assert.ok(isBuiltin(name), name);
      return require(name);
    },
    Buffer, Uint8Array, Error, AbortController, setTimeout, clearTimeout, setImmediate,
    process: { env: {}, stdin: {}, on: processEvents.on.bind(processEvents), stderr: { write() {} }, stdout: { write(line) {
      const message = JSON.parse(line);
      messages.push(message);
      if (message.method?.startsWith('host.')) {
        hostCalls.push(message);
        queueMicrotask(() => {
          try {
            if (!onHostCall) throw new Error('Unexpected host call: ' + message.method);
            receive({ id: message.id, result: onHostCall(message.method, message.params) });
          } catch (error) {
            receive({ id: message.id, error: { code: 'HOST_ERROR', message: error.message } });
          }
        });
      } else if (pending.has(message.id)) {
        const waiter = pending.get(message.id);
        pending.delete(message.id);
        if (message.error) waiter.reject(Object.assign(new Error(message.error.message), { code: message.error.code }));
        else waiter.resolve(message.result);
      }
    } } }
  });
  return {
    messages, hostCalls,
    invoke(handler, args = {}, method = 'tool.invoke') {
      return new Promise((resolve, reject) => {
        const id = 'sample-' + ++seq;
        pending.set(id, { resolve, reject });
        receive({ id, method, params: { handler, args } });
      });
    },
    close: () => readline.emit('close')
  };
}

test('demo echo keeps its JSON result and host file write without unsupported events', async () => {
  const env = sampleFixture('community.demo-kit', { onHostCall: () => ({ ok: true }) });
  try {
    assert.deepEqual(await env.invoke('tools.echo', { text: 'hello' }), {
      text: 'hello', length: 5, plugin: 'community.demo-kit', runtime: 'process'
    });
    assert.deepEqual(env.hostCalls.map(({ method, params }) => ({ method, params })), [
      { method: 'host.fs.write', params: { path: 'data://echo.log', content: 'hello\n' } }
    ]);
    assert.equal(env.messages.some(message => message.method === 'plugin.event'), false);
  } finally { env.close(); }
});

test('SSH connection status remains queryable through connect, close, reload and failure', async () => {
  let servers = [{ id: 'server', host: 'server.example', username: 'fixture', auth: 'password', password: 'private-fixture' }];
  const clients = [];
  class Client extends EventEmitter {
    constructor() { super(); clients.push(this); }
    connect(config) {
      this.config = config;
      queueMicrotask(() => {
        if (config.host === 'broken.example') this.emit('error', new Error('fixture connection failure'));
        else this.emit('ready');
      });
    }
    end() { this.ended = true; this.emit('close'); }
  }
  const env = sampleFixture('ssh-manager', { modules: {
    ssh2: { Client },
    fs: { readFileSync(file) { assert.ok(file.endsWith('/servers.json')); return JSON.stringify({ servers }); } }
  } });
  try {
    assert.equal((await env.invoke('ui.connect', { serverId: 'server' }, 'ui.invoke')).server.status, 'online');
    const connected = await env.invoke('tools.list');
    assert.equal(connected.servers[0].status, 'online');
    assert.equal('password' in connected.servers[0], false);
    clients[0].emit('close');
    assert.equal((await env.invoke('ui.status', {}, 'ui.invoke')).servers[0].status, 'offline');
    assert.equal((await env.invoke('ui.connect', { serverId: 'server' }, 'ui.invoke')).server.status, 'online');
    assert.deepEqual(await env.invoke('ui.disconnect', { serverId: 'server' }, 'ui.invoke'), { ok: true });
    assert.equal((await env.invoke('tools.list')).servers[0].status, 'offline');
    servers = [{ ...servers[0], host: 'broken.example' }];
    const reloaded = await env.invoke('ui.reload', {}, 'ui.invoke');
    assert.equal(reloaded.servers[0].status, 'offline');
    assert.equal(reloaded.servers[0].error, 'fixture connection failure');
    assert.equal(clients.length, 3);
    assert.equal(env.hostCalls.length, 0);
    assert.equal(env.messages.some(message => message.method === 'plugin.event'), false);
    assert.equal(JSON.stringify(env.messages).includes('private-fixture'), false);
  } finally { env.close(); }
});

test('toolDelegate preserves execution identity across progress and final reads', async () => {
  const env = sdkFixture();
  const delegate = env.sdk.toolDelegate(async function* (context) {
    assert.equal(context.toolName, 'writeFile');
    assert.equal(context.arguments.path, 'a.txt');
    yield 'working';
    return { written: true };
  });
  const identity = { executionId: 'execution-1', runId: 'run-1', callId: 'call-1', toolName: 'writeFile' };
  const first = await delegate({ ...identity, operation: 'start', arguments: { path: 'a.txt' } });
  assert.equal(first.type, 'progress');
  assert.equal(first.chunk, 'working');
  const last = await delegate({ ...identity, operation: 'next' });
  assert.equal(last.type, 'completed');
  assert.equal(last.data.written, true);
  await assert.rejects(delegate({ ...identity, operation: 'start', arguments: {} }), /Duplicate/);
});

test('toolDelegate cancel aborts only the matching invocation and rejects forged identities', async () => {
  const env = sdkFixture();
  let signal;
  const delegate = env.sdk.toolDelegate(async function* (context) {
    signal = context.signal;
    yield 'ready';
    return null;
  });
  const identity = { executionId: 'execution-2', runId: 'run-2', callId: 'call-2', toolName: 'writeFile' };
  await delegate({ ...identity, operation: 'start', arguments: {} });
  await assert.rejects(delegate({ ...identity, runId: 'forged', operation: 'cancel' }), /Unknown/);
  assert.equal(signal.aborted, false);
  const result = await delegate({ ...identity, operation: 'cancel' });
  assert.equal(result.type, 'completed');
  assert.equal(signal.aborted, true);
});
