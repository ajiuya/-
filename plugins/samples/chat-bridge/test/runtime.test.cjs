'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { isBuiltin } = require('node:module');
const test = require('node:test');
const vm = require('node:vm');
const { buildSync } = require('esbuild');

const source = buildSync({
  entryPoints: [path.resolve(__dirname, '../src/index.ts')],
  bundle: true, platform: 'node', format: 'cjs', target: 'node18', write: false,
  logLevel: 'silent',
  alias: { '@jieapi/plugin-sdk': path.resolve(__dirname, '../../../sdk/src/index.ts') }
}).outputFiles[0].text;

function fixture() {
  const readline = new EventEmitter();
  const messages = [];
  vm.runInNewContext(source, {
    require(name) {
      if (name === 'node:readline') return { createInterface: () => readline };
      assert.ok(isBuiltin(name), name);
      return require(name);
    },
    Buffer, Uint8Array, Error, AbortController, setTimeout, clearTimeout, setImmediate,
    process: { env: {}, stdin: {}, stdout: { write(line) { messages.push(JSON.parse(line)); } } }
  });
  return {
    messages,
    async invoke(id, method, handler, args = {}) {
      readline.emit('line', JSON.stringify({ jsonrpc: '2.0', id, method, params: { handler, args } }));
      await new Promise(resolve => setImmediate(resolve));
      return messages.find(message => message.id === id);
    }
  };
}

test('permission observation returns immediately with a read-only notice and redacts arguments', async () => {
  const env = fixture();
  const reply = await env.invoke(1, 'hook.invoke', 'hooks.observePermission', {
    sessionId: 'session-1', callId: 'call-1', toolName: 'Bash',
    arguments: { Authorization: 'private-fixture' }
  });
  assert.equal(reply.jsonrpc, '2.0');
  assert.equal(reply.result.decision, undefined);
  assert.deepEqual(reply.result.logs, ['授权仍由宿主原生界面处理。']);
  assert.equal(env.messages.some(message => message.method === 'plugin.event'), false);
  assert.equal(env.messages.filter(message => message.id === 1).length, 1);
  assert.ok(!JSON.stringify(env.messages).includes('private-fixture'));
  assert.ok(!env.messages.some(message => /host\..*resolve/.test(message.method || '')));
});

test('a page cannot invoke a handler to approve native requests', async () => {
  const env = fixture();
  const reply = await env.invoke(2, 'ui.invoke', 'ui.permissionDecision', { requestId: 'call-1', decision: 'allow' });
  assert.equal(reply.error.code, 'HANDLER_NOT_FOUND');
});

test('run completion returns read-only logs and tool.invoke/ui.invoke remain NDJSON compatible', async () => {
  const env = fixture();
  const finished = await env.invoke(3, 'hook.invoke', 'hooks.runFinished', {
    sessionId: 'session-1', status: 'success', Authorization: 'private-fixture'
  });
  assert.equal(finished.result.decision, undefined);
  assert.deepEqual(finished.result.logs, ['已观察到会话运行结束。']);
  assert.equal(env.messages.some(message => message.method === 'plugin.event'), false);
  assert.ok(!JSON.stringify(env.messages).includes('private-fixture'));
  assert.ok(!env.messages.some(message => /host\..*resolve/.test(message.method || '')));
  for (const [id, method] of [[4, 'tool.invoke'], [5, 'ui.invoke']]) {
    const reply = await env.invoke(id, method, 'actions.notifySession', { sessionId: 'session-1' });
    assert.equal(reply.jsonrpc, '2.0');
    assert.ok(reply.result.message.includes('session-'));
  }
});
