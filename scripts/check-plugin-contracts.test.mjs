import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { checkHostMethods, collectHostSurface, collectStringSet, protectedMethods } from './check-host-methods.mjs';
import { collectCanonicalAliases } from './check-page-bridge.mjs';
import { checkNativeSupport } from './check-plugin-manifests.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const output = join(root, 'app/build/batch15-gateway-checks/fixtures');
const base = 'app/src/main/java/com/aicode/feature/plugin';
const guard = [...protectedMethods].map(method => JSON.stringify(method)).join(', ');
function fixture() {
  mkdirSync(output, { recursive: true });
  const project = mkdtempSync(join(output, 'method-'));
  const write = (file, data) => {
    mkdirSync(dirname(join(project, file)), { recursive: true });
    writeFileSync(join(project, file), data);
  };
  const gateway = `val PROTECTED_METHODS = setOf(${guard})\nwhen (api) { "context" -> context(); "tools.list" -> tools() }`;
  const extension = 'class Api : PluginHostApi { override val methods = setOf("app.info", "log"); when (method) { "app.info" -> info(); "log" -> log() } }';
  const sdk = "'host.tools.list': Method;\n'host.app.info': Method;\n'host.log': Method;\n";
  write(`${base}/runtime/PluginHostGateway.kt`, gateway);
  write(`${base}/presentation/Api.kt`, extension);
  write('plugins/sdk/types/host.d.ts', sdk);
  return { project, write, gateway, extension, sdk };
}

test('multi-source host inventory retains ownership and canonical SDK mapping', () => {
  const f = fixture();
  assert.equal(checkHostMethods(f.project).count, 3);
  assert.equal(collectHostSurface(f.project).files.length, 2);
  assert.equal(collectHostSurface(f.project).owners.get('app.info'), `${base}/presentation/Api.kt`);
});

test('duplicate runtime and extension owners are rejected', () => {
  const f = fixture();
  f.write(`${base}/runtime/PluginHostGateway.kt`, f.gateway.replace('"context"', '"app.info"'));
  assert.throws(() => checkHostMethods(f.project), /Duplicate host routing app.info/);
});

test('extension dispatch and method tables are compared in both directions', () => {
  const f = fixture();
  f.write(`${base}/presentation/Api.kt`, f.extension.replace('"log" -> log()', '"hidden" -> log()'));
  assert.throws(() => checkHostMethods(f.project), /Advertised method has no dispatch branch: log/);
  f.write(`${base}/presentation/Api.kt`, f.extension.replace('"log" -> log()', '"log" -> log(); "hidden" -> hidden()'));
  assert.throws(() => checkHostMethods(f.project), /Dispatch branch missing from method table: hidden/);
});

test('protected guards cannot silently lose entries or drift from the contract', () => {
  const f = fixture();
  f.write(`${base}/runtime/PluginHostGateway.kt`, f.gateway.replace('"tools.resolve", ', ''));
  assert.throws(() => checkHostMethods(f.project), /missing: tools.resolve/);
  f.write(`${base}/runtime/PluginHostGateway.kt`, f.gateway.replace('setOf(', 'setOf("new.guard", '));
  assert.throws(() => checkHostMethods(f.project), /unknown: new.guard/);
});

test('protected declarations and page-only process methods are rejected explicitly', () => {
  const f = fixture();
  f.write('plugins/sdk/types/host.d.ts', f.sdk + "'host.tools.resolve': Method;\n");
  assert.throws(() => checkHostMethods(f.project), /Protected user decisions declared by SDK/);
  f.write('plugins/sdk/types/host.d.ts', f.sdk + "'host.plugin.invoke': Method;\n");
  f.write(`${base}/presentation/Api.kt`, f.extension.replace('"log");', '"log", "plugin.invoke");').replace('"log" -> log()', '"log" -> log(); "plugin.invoke" -> invoke()'));
  assert.throws(() => checkHostMethods(f.project), /Page-local methods exposed as process host APIs/);
});

test('SDK duplicate, missing and unimplemented declarations fail closed', () => {
  const f = fixture();
  f.write('plugins/sdk/types/host.d.ts', f.sdk + "'host.log': Method;\n");
  assert.throws(() => checkHostMethods(f.project), /Duplicate SDK/);
  f.write('plugins/sdk/types/host.d.ts', f.sdk.replace("'host.log': Method;\n", ''));
  assert.throws(() => checkHostMethods(f.project), /Host methods missing from SDK/);
  f.write('plugins/sdk/types/host.d.ts', f.sdk + "'host.unknown': Method;\n");
  assert.throws(() => checkHostMethods(f.project), /SDK methods missing from host/);
});

test('actual canonical helper keeps one bare alias and single prefix removal', () => {
  const source = readFileSync(join(root, base, 'runtime/PluginHostGateway.kt'), 'utf8');
  assert.deepEqual([...collectCanonicalAliases(source)], [['log.write', 'log']]);
  assert.throws(() => collectCanonicalAliases(source.replace('method.removePrefix("host.")', 'method.removePrefix("host.").removePrefix("host.")')), /exactly one/);
  assert.throws(() => collectCanonicalAliases(source.replace('"log.write" -> "log"', '"host.log.write" -> "log"')), /bare log.write/);
  assert.deepEqual([...collectStringSet(source, 'PROTECTED_METHODS')], [...protectedMethods]);
});

const permissionNames = ['modelAccess', 'shizuku', 'overlay', 'backup', 'httpTransform', 'autostart'];
const parser = 'private val SUPPORTED = setOf("skills", "configPage")\nwhen (key) { ' +
  permissionNames.map(name => `"${name}" -> Capability`).join('; ') + ' }';
const strict = names => ({ type: 'object', additionalProperties: false, properties: Object.fromEntries(names.map(name => [name, {}])) });
const schema = { properties: { contributes: strict(['skills', 'configPage']), permissions: strict(permissionNames) } };

test('native contribution and all six permission names match schema strictly', () => {
  assert.deepEqual(checkNativeSupport(schema, parser), []);
});

test('backend SDK operations match the actual file and terminal adapter wire calls', () => {
  const source = readFileSync(join(root, base, 'runtime/PluginExecutionBackendAdapter.kt'), 'utf8');
  const declarations = readFileSync(join(root, 'plugins/sdk/types/host.d.ts'), 'utf8');
  const files = source.slice(source.indexOf('private inner class Files'), source.indexOf('private inner class Terminals'));
  const terminals = source.slice(source.indexOf('private inner class Terminals'), source.indexOf('\n    companion object'));
  const declared = name => {
    const match = new RegExp(`export type ${name} =([\\s\\S]*?);`).exec(declarations);
    assert.ok(match, name);
    return [...new Set([...match[1].matchAll(/'([A-Za-z]+)'/g)].map(item => item[1]))].sort();
  };
  const actual = section => [...new Set([
    ...[...section.matchAll(/\b(?:call|terminalCall|values)\("([A-Za-z]+)"/g)].map(match => match[1]),
    ...[...section.matchAll(/put\("op", "([A-Za-z]+)"\)/g)].map(match => match[1])
  ])].sort();
  assert.ok(files.length > 1000);
  assert.ok(terminals.length > 1000);
  assert.deepEqual(declared('ExecutionBackendFsOp'), actual(files));
  assert.deepEqual(declared('ExecutionBackendTerminalOp'), actual(terminals));
  assert.ok(actual(files).includes('readStream'));
  assert.ok(actual(files).includes('writeStream'));
  assert.ok(actual(terminals).includes('close'));
});

test('workflow SDK event names follow the bound production event bus', () => {
  const source = readFileSync(join(root, base, 'runtime/PluginWorkflowEventBus.kt'), 'utf8');
  const declarations = readFileSync(join(root, 'plugins/sdk/types/host.d.ts'), 'utf8');
  const match = /export type WorkflowStreamEvent =([\s\S]*?);\s*export interface WorkflowEmitParams/.exec(declarations);
  assert.ok(match);
  const declared = [...match[1].matchAll(/type: '([A-Za-z.]+)'/g)].map(item => item[1]).sort();
  assert.deepEqual(declared, [...collectStringSet(source, 'EVENT_TYPES')].sort());
  assert.equal(declared.includes('modeChanged'), false);
});

test('external session host methods retain local-source and monotonic revision validation', () => {
  const source = readFileSync(join(root, base, 'runtime/PluginSessionHostService.kt'), 'utf8');
  const methods = ['upsert', 'replaceAll', 'remove', 'setExternalLoading', 'setExternalError', 'setExternalThinking'];
  for (const name of methods) {
    const match = new RegExp(`fun ${name}\\([\\s\\S]*?(?=\\n    (?:private )?fun |$)`).exec(source);
    assert.ok(match, name);
    assert.match(match[0], /requireExternal\(context, params\)/, name);
    assert.match(match[0], /revision\(params\)/, name);
  }
  assert.match(source, /context\.capture\.content\.externalSessions\.firstOrNull \{ it\.localId == id \}/);
  const registry = readFileSync(join(root, base, 'runtime/PluginSessionRegistry.kt'), 'utf8');
  assert.match(registry, /revision < 0 \|\| revision <= state\.publisherRevision/);
  assert.match(registry, /state\.owner\.requireCaller\(context\)/);
});

test('native support comparison catches additions and deletions on either side', () => {
  const missing = structuredClone(schema);
  delete missing.properties.contributes.properties.skills;
  delete missing.properties.permissions.properties.autostart;
  assert.equal(checkNativeSupport(missing, parser).length, 2);
  const extra = structuredClone(schema);
  extra.properties.contributes.properties.review = {};
  extra.properties.permissions.properties.Root = {};
  assert.equal(checkNativeSupport(extra, parser).length, 2);
  const permissive = structuredClone(schema);
  permissive.properties.permissions.additionalProperties = true;
  assert.match(checkNativeSupport(permissive, parser)[0], /严格对象/);
});
