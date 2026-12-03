'use strict';

const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const { spawnSync } = require('node:child_process');
const os = require('node:os');
const net = require('node:net');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');

const source = fs.readFileSync(path.join(__dirname, '../dist/ipc.js'), 'utf8');

function ownershipFixture(options = {}) {
  const actions = [];
  let exists = false;
  let mask = options.mask ?? 0o022;
  let kind = 'socket';
  const parent = { dev: 1, ino: 10, uid: 10001, gid: 10001 };
  const socket = { dev: 1, ino: 20, uid: options.sameOwner ? 10001 : 0, gid: options.sameOwner ? 10001 : 0, mode: 0 };
  const target = { mode: 0o640 };
  const stats = (value, type) => ({
    ...value,
    isDirectory: () => type === 'directory',
    isSocket: () => type === 'socket',
    isSymbolicLink: () => type === 'symlink'
  });
  const fakeFs = {
    mkdirSync() {},
    lstatSync(name) {
      if (name === '/owned') return stats(parent, 'directory');
      if (!exists) throw Object.assign(new Error('absent'), { code: 'ENOENT' });
      return stats(socket, kind);
    },
    lchownSync(name, uid, gid) {
      actions.push(['lchown', name, uid, gid]);
      if (options.chownFails) throw Object.assign(new Error('ownership denied'), { code: 'EACCES' });
      socket.uid = uid;
      socket.gid = gid;
      if (options.replaceSocket) socket.ino++;
      if (options.replaceParent) parent.ino++;
    },
    chmodSync() { throw new Error('Path-following chmod must never run'); },
    unlinkSync() { throw new Error('SDK must not unlink a replacement path'); }
  };
  class FakeServer extends EventEmitter {
    listening = false;
    listen(options) {
      assert.equal(options.path, '/owned/ipc.sock');
      assert.equal(options.exclusive, true);
      exists = true;
      this.listening = true;
      socket.mode = 0o777 & ~mask;
      queueMicrotask(() => {
        if (optionsForFixture.replaceWithSymlink) kind = 'symlink';
        this.emit('listening');
      });
    }
    close(callback) { actions.push(['close']); this.listening = false; exists = false; callback(); }
    unref() { actions.push(['unref']); }
  }
  const optionsForFixture = options;
  const module = { exports: {} };
  vm.runInNewContext(source, {
    module, exports: module.exports,
    require(name) {
      if (name === 'node:fs') return fakeFs;
      if (name === 'node:net') return { createServer: () => new FakeServer() };
      return require(name);
    },
    process: {
      getuid: () => options.nonRoot ? 2000 : 0,
      umask(value) { const previous = mask; if (value !== undefined) mask = value; return previous; }
    },
    Buffer, Uint8Array, Error, AbortController, setTimeout, clearTimeout, setImmediate
  });
  return {
    actions, socket, target, mask: () => mask,
    server: new module.exports.PluginIpcServer({ socketPath: '/owned/ipc.sock', token: 'private' })
  };
}

test('guest root assigns only its bound socket to the host-owned parent with mode 0600', async () => {
  const env = ownershipFixture();
  await env.server.start();
  assert.deepEqual(env.actions, [['lchown', '/owned/ipc.sock', 10001, 10001]]);
  assert.equal(env.socket.uid, 10001);
  assert.equal(env.socket.gid, 10001);
  assert.equal(env.socket.mode, 0o600);
  assert.equal(env.mask(), 0o022);
  await env.server.close();
});

test('same-owner sockets need no chown and non-root callers reject mismatched ownership', async () => {
  const same = ownershipFixture({ sameOwner: true, nonRoot: true });
  await same.server.start();
  assert.deepEqual(same.actions, []);
  await same.server.close();
  const different = ownershipFixture({ nonRoot: true });
  await assert.rejects(different.server.start(), error => error.code === 'IPC_SOCKET_OWNER');
  assert.deepEqual(different.actions, [['close']]);
  await different.server.close();
});

test('ownership failures and stricter original umasks fail startup and restore the original mask', async () => {
  for (const [options, code] of [[{ chownFails: true }, 'EACCES'], [{ mask: 0o777 }, 'IPC_SOCKET_INVALID']]) {
    const env = ownershipFixture(options);
    await assert.rejects(env.server.start(), error => error.code === code);
    assert.equal(env.server.isReady, false);
    assert.equal(env.mask(), options.mask ?? 0o022);
    await env.server.close();
  }
});

test('replaced sockets and parents produce an explicit unknown cleanup result without deleting the replacement', async () => {
  for (const options of [{ replaceSocket: true }, { replaceParent: true }, { replaceWithSymlink: true }]) {
    const env = ownershipFixture(options);
    await assert.rejects(env.server.start(), error => error.code === 'IPC_CLEANUP_UNKNOWN');
    assert.equal(env.server.isReady, false);
    await assert.rejects(env.server.close(), error => error.code === 'IPC_CLEANUP_UNKNOWN');
    assert.equal(env.actions.some(action => action[0] === 'close'), false);
    assert.equal(env.target.mode, 0o640);
    assert.equal(env.mask(), 0o022);
  }
});

test('real replacement symlinks and their target modes survive unknown cleanup and owned process exit', async () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'ajiu-ipc-replacement-'));
  const socketPath = path.join(dir, 'ipc.sock');
  const target = path.join(dir, 'target');
  const retired = path.join(dir, 'retired.sock');
  const script = `
    const fs = require('node:fs');
    const { PluginIpcServer } = require(${JSON.stringify(path.resolve(__dirname, '../dist/ipc.js'))});
    (async () => {
      const server = new PluginIpcServer({ socketPath: ${JSON.stringify(socketPath)}, token: 'fixture' });
      await server.start();
      fs.renameSync(${JSON.stringify(socketPath)}, ${JSON.stringify(retired)});
      fs.writeFileSync(${JSON.stringify(target)}, 'keep', { mode: 0o640 });
      const before = fs.statSync(${JSON.stringify(target)}).mode;
      fs.symlinkSync(${JSON.stringify(target)}, ${JSON.stringify(socketPath)});
      let code;
      try { await server.close(); } catch (error) { code = error.code; }
      process.stdout.write(JSON.stringify({ code, ready: server.isReady, before, after: fs.statSync(${JSON.stringify(target)}).mode }));
      process.exit(0);
    })().catch(() => process.exit(1));
  `;
  try {
    const result = spawnSync(process.execPath, ['-e', script], { encoding: 'utf8', timeout: 5000 });
    assert.equal(result.status, 0, result.stderr);
    const state = JSON.parse(result.stdout);
    assert.equal(state.code, 'IPC_CLEANUP_UNKNOWN');
    assert.equal(state.ready, false);
    assert.equal(state.before, state.after);
    assert.equal(fs.lstatSync(socketPath).isSymbolicLink(), true);
    assert.equal(fs.readFileSync(target, 'utf8'), 'keep');
    assert.equal(fs.statSync(target).mode, state.before);
    const error = await new Promise(resolve => {
      const socket = net.connect({ path: retired });
      socket.once('error', resolve);
      socket.once('connect', () => { socket.destroy(); resolve(null); });
    });
    assert.equal(error?.code, 'ECONNREFUSED');
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});
