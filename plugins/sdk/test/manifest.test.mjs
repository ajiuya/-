import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { checkRefs, validate } from '../../../scripts/check-plugin-manifests.mjs';

const schema = JSON.parse(readFileSync(new URL('../../schema/plugin.schema.json', import.meta.url), 'utf8'));
const template = JSON.parse(readFileSync(new URL('../../template/plugin.json', import.meta.url), 'utf8'));
const errorsFor = (manifest) => {
  const errors = [];
  validate(schema, manifest, 'plugin', errors, schema);
  return errors;
};
const withHook = (event, mode) => ({
  ...template,
  contributes: { hooks: [{ id: 'test', event, handler: 'hooks.test', ...(mode ? { mode } : {}) }] }
});

test('the complete manifest schema has no broken references', () => {
  assert.deepEqual(checkRefs(schema), []);
  for (const key of ['skills', 'agents', 'mcp', 'tools', 'uiEntries', 'workspaceTools', 'providers',
    'sessionSources', 'shizuku', 'backup', 'modelAccess', 'overlay', 'executionBackends', 'workflows', 'sessions']) {
    assert.ok(key in schema.properties.contributes.properties, key);
  }
});

test('permission review is an observation and cannot declare a review or transform handler', () => {
  assert.deepEqual(errorsFor(withHook('agent.permission.review')), []);
  assert.deepEqual(errorsFor(withHook('agent.permission.review', 'observe')), []);
  assert.ok(errorsFor(withHook('agent.permission.review', 'review')).length > 0);
  assert.ok(errorsFor(withHook('agent.permission.review', 'transform')).length > 0);
});

test('all writable hooks keep their exact transform declaration', () => {
  for (const event of ['agent.tool.before', 'agent.tool.after', 'agent.http.before']) {
    assert.deepEqual(errorsFor(withHook(event, 'transform')), [], event);
    assert.ok(errorsFor(withHook(event, 'observe')).length > 0, event);
    assert.ok(errorsFor(withHook(event)).length > 0, event);
  }
});

test('lifecycle hooks remain observe-only and unknown manifest fields are rejected', () => {
  assert.deepEqual(errorsFor(withHook('app.started')), []);
  assert.ok(errorsFor(withHook('app.started', 'transform')).length > 0);
  assert.ok(errorsFor({ ...template, approvalDelegate: true }).length > 0);
  const manifest = withHook('app.started');
  manifest.contributes.hooks[0].unexpected = true;
  assert.ok(errorsFor(manifest).length > 0);
});

const permissionKeys = ['modelAccess', 'shizuku', 'overlay', 'backup', 'httpTransform', 'autostart'];

test('permissions accepts exactly the six parser-supported purpose objects', () => {
  assert.deepEqual(Object.keys(schema.properties.permissions.properties).sort(), [...permissionKeys].sort());
  assert.deepEqual(errorsFor({ ...template, permissions: {} }), []);
  const permissions = Object.fromEntries(permissionKeys.map(key => [key, { purpose: 'Use ' + key }]));
  assert.deepEqual(errorsFor({ ...template, permissions }), []);
  for (const key of permissionKeys) {
    for (const purpose of ['读取模型', 'x'.repeat(200), '\ufeff', ' x ', '\u2028x']) {
      assert.deepEqual(errorsFor({ ...template, permissions: { [key]: { purpose } } }), [], key);
    }
  }
});

test('permissions rejects unknown keys, wrong shapes, blank/control/oversized purposes', () => {
  for (const permissions of [null, [], true, 'purpose', { root: { purpose: 'host' } }]) {
    assert.ok(errorsFor({ ...template, permissions }).length > 0);
  }
  for (const key of permissionKeys) {
    for (const declaration of [true, null, [], 'why', {}, { purpose: true }, { purpose: 'why', enabled: true }]) {
      assert.ok(errorsFor({ ...template, permissions: { [key]: declaration } }).length > 0, key);
    }
    for (const purpose of ['', ' ', '\t', '\n', '\u00a0\u1680\u2000\u2028\u2029\u202f\u205f\u3000',
      'x'.repeat(201), 'x\ny', 'x\u0000y', 'x\u007fy', 'x\u0085y', 'x\u009fy', 'x\n', 'x\r', 'x\r\n']) {
      assert.ok(errorsFor({ ...template, permissions: { [key]: { purpose } } }).length > 0, key + JSON.stringify(purpose));
    }
  }
});

test('future contribution IDLs are isolated definitions and cannot be installed as contributions', () => {
  const values = {
    executionBackends: [{ id: 'remote', title: 'Remote', capabilities: { workspaceDiscovery: 'register' }, handlers: { fs: 'fs.call', exec: 'exec.call' } }],
    workflows: [{ id: 'chat', title: 'Chat', handlers: { startTurn: 'chat.start', cancelTurn: 'chat.cancel' } }],
    sessions: [{ id: 'external', title: 'External', handlers: { readMessages: 'sessions.read' } }]
  };
  for (const [key, value] of Object.entries(values)) {
    assert.equal(key in schema.properties.contributes.properties, true, key);
    const errors = [];
    validate(schema.$defs[key], value, key, errors, schema);
    assert.deepEqual(errors, [], key);
    assert.deepEqual(errorsFor({ ...template, contributes: { [key]: value } }), [], key);
    assert.deepEqual(errorsFor({ ...template, contributes: { ...template.contributes, [key]: [] } }), [], key);
    const invalid = structuredClone(value);
    invalid[0].handlers.unimplemented = 'unsafe';
    const invalidErrors = [];
    validate(schema.$defs[key], invalid, key, invalidErrors, schema);
    assert.ok(invalidErrors.length > 0, key);
  }
});

test('future IDLs retain required handlers, limits and exact backend capability enums', () => {
  for (const [key, handlers] of [['workflows', { startTurn: 'start' }], ['sessions', {}]]) {
    const errors = [];
    validate(schema.$defs[key], [{ id: 'test', title: 'Test', handlers }], key, errors, schema);
    assert.ok(errors.length > 0, key);
  }
  const backend = schema.$defs.executionBackends;
  for (const capabilities of [{ workspaceDiscovery: 'other' }, { projectConfigLocation: 'other' }, { root: true }]) {
    const errors = [];
    validate(backend, [{ id: 'test', title: 'Test', handlers: { fs: 'fs.call', exec: 'exec.call' }, capabilities }], 'backend', errors, schema);
    assert.ok(errors.length > 0);
  }
  for (const key of ['executionBackends', 'workflows', 'sessions']) assert.equal(schema.$defs[key].maxItems, 32);
  assert.ok('sessionSources' in schema.properties.contributes.properties);
});

test('anyOf validates at least one branch while preserving sibling constraints', () => {
  const union = { type: 'string', minLength: 2, anyOf: [{ const: 'ok' }, { const: 'yes' }] };
  const check = value => { const errors = []; validate(union, value, 'value', errors, union); return errors; };
  assert.deepEqual(check('ok'), []);
  assert.deepEqual(check('yes'), []);
  assert.ok(check('no').length > 0);
  assert.ok(check(1).length > 0);
  const overlapping = { anyOf: [{ type: 'string' }, { const: 'ok' }] };
  const errors = [];
  validate(overlapping, 'ok', 'value', errors, overlapping);
  assert.deepEqual(errors, []);
});

test('only nonempty three-axis contributions require runtime and page-only manifests stay compatible', () => {
  const { runtime: unused, ...withoutRuntime } = template;
  void unused;
  assert.deepEqual(errorsFor({ ...withoutRuntime, contributes: { configPage: 'ui/config.html' } }), []);
  const values = {
    executionBackends: [{ id: 'remote', title: 'Remote', handlers: { fs: 'fs.call', exec: 'exec.call' } }],
    workflows: [{ id: 'chat', title: 'Chat', handlers: { startTurn: 'chat.start', cancelTurn: 'chat.cancel' } }],
    sessions: [{ id: 'external', title: 'External', handlers: { readMessages: 'external.read' } }]
  };
  for (const [key, value] of Object.entries(values)) {
    assert.ok(errorsFor({ ...withoutRuntime, contributes: { [key]: value } }).some(error => error.includes('runtime')), key);
    assert.deepEqual(errorsFor({ ...withoutRuntime, contributes: { configPage: 'ui/config.html', [key]: [] } }), [], key);
  }
});

test('backend declarations require handlers for enabled capabilities and reject unavailable capabilities', () => {
  const backend = { id: 'remote', title: 'Remote', handlers: { fs: 'fs.call', exec: 'exec.call' } };
  const manifest = value => ({ ...template, contributes: { executionBackends: [value] } });
  assert.deepEqual(errorsFor(manifest(backend)), []);
  for (const handlers of [{}, { fs: 'fs.call' }, { exec: 'exec.call' }]) {
    assert.ok(errorsFor(manifest({ ...backend, handlers })).length > 0);
  }
  assert.deepEqual(errorsFor(manifest({ ...backend, handlers: {}, capabilities: { filesystem: false, command: false } })), []);
  assert.ok(errorsFor(manifest({ ...backend, capabilities: { terminal: true } })).length > 0);
  assert.deepEqual(errorsFor(manifest({ ...backend, handlers: { ...backend.handlers, terminal: 'terminal.call' }, capabilities: { terminal: true } })), []);
  for (const capabilities of [{ fileWatch: true }, { portForward: true }, { projectConfigLocation: 'workspaceDir' }]) {
    assert.ok(errorsFor(manifest({ ...backend, capabilities })).length > 0);
  }
  assert.deepEqual(errorsFor(manifest({ ...backend, capabilities: { isRemoteEnvironment: false, projectConfigLocation: 'workspaceDir' } })), []);
});

test('workflow optional capabilities require their handlers and reject removed permission modes', () => {
  const workflow = { id: 'chat', title: 'Chat', handlers: { startTurn: 'chat.start', cancelTurn: 'chat.cancel' } };
  const manifest = value => ({ ...template, contributes: { workflows: [value] } });
  for (const [capability, handler] of [['compaction', 'compact'], ['titleGeneration', 'generateTitle']]) {
    assert.ok(errorsFor(manifest({ ...workflow, capabilities: { [capability]: true } })).length > 0, capability);
    assert.deepEqual(errorsFor(manifest({ ...workflow, capabilities: { [capability]: true }, handlers: { ...workflow.handlers, [handler]: 'chat.optional' } })), [], capability);
  }
  assert.ok(errorsFor(manifest({ ...workflow, mode: 'plan' })).length > 0);
  assert.ok(errorsFor(manifest({ ...workflow, capabilities: { mode: 'build' } })).length > 0);
});

test('legacy session source handlers remain distinct from external session mutation handlers', () => {
  const legacy = {
    id: 'legacy', title: 'Legacy', handlers: {
      listSessions: 'legacy.list', readSession: 'legacy.read', sendMessage: 'legacy.send',
      interruptSession: 'legacy.interrupt', createSession: 'legacy.create', refresh: 'legacy.refresh'
    }
  };
  const external = {
    id: 'external', title: 'External', handlers: {
      readMessages: 'external.read', refresh: 'external.refresh', createSession: 'external.create',
      deleteSession: 'external.delete', renameSession: 'external.rename', pinSession: 'external.pin'
    }
  };
  assert.deepEqual(errorsFor({ ...template, contributes: { sessionSources: [legacy], sessions: [external] } }), []);
  assert.ok(errorsFor({ ...template, contributes: { sessions: [legacy] } }).length > 0);
  assert.ok(errorsFor({ ...template, contributes: { sessionSources: [external] } }).length > 0);
});
