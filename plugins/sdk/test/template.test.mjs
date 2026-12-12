import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

test('the standalone template resolves the SDK package without a sibling checkout', () => {
  const pkg = JSON.parse(readFileSync(new URL('../../template/package.json', import.meta.url), 'utf8'));
  const build = readFileSync(new URL('../../template/build.mjs', import.meta.url), 'utf8');
  assert.equal(pkg.devDependencies['@jieapi/plugin-sdk'], '^0.2.0');
  assert.doesNotMatch(build, /\.\.\/sdk\b/);
});
