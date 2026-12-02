import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';
import test from 'node:test';

const script = new URL('../.github/scripts/check-openapi-operation-ids.mjs', import.meta.url);

function document(paths) {
  return JSON.stringify({ openapi: '3.0.0', paths }, null, 2);
}

function operation(operationId) {
  return { operationId, responses: { 200: { description: 'ok' } } };
}

function run(t, base, head) {
  const root = mkdtempSync(join(tmpdir(), 'openapi-operation-id-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const basePath = join(root, 'base.json');
  const headPath = join(root, 'head.json');
  writeFileSync(basePath, base);
  writeFileSync(headPath, head);
  return spawnSync(process.execPath, [script.pathname, '--base', basePath, '--head', headPath], {
    encoding: 'utf8',
  });
}

test('既存の据え置き springdoc _N 群は通す', t => {
  const api = document({
    '/teams': { get: operation('list_1'), post: operation('list_2') },
  });
  const result = run(t, api, api);
  assert.equal(result.status, 0, result.stderr);
});

test('変更された _N と不変の同stem兄弟を検出する', t => {
  const base = document({
    '/teams': { get: operation('find_1'), post: operation('find_2') },
    '/members': { get: operation('lookup') },
  });
  const head = document({
    '/teams': { get: operation('find_1'), post: operation('find_2') },
    '/members': { get: operation('find_3') },
  });
  const result = run(t, base, head);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /GET \/members/);
  assert.match(result.stderr, /find_3/);
});

test('unsuffixed ID と _N、および _N とさらに付加された _N を同stem兄弟として検出する', t => {
  const result = run(t,
    document({
      '/plain': { get: operation('find') },
      '/suffix': { get: operation('find_1') },
    }),
    document({
      '/plain': { get: operation('find') },
      '/suffix': { get: operation('find_1') },
      '/new-plain': { get: operation('find_2') },
      '/new-suffix': { get: operation('find_1_1') },
    }),
  );
  assert.equal(result.status, 1);
  assert.match(result.stderr, /GET \/new-plain.*find_2/);
  assert.match(result.stderr, /GET \/new-suffix.*find_1_1/);
});

test('同一操作の同stem _N 番号変更を検出する', t => {
  const result = run(t,
    document({ '/teams': { get: operation('find_1') } }),
    document({ '/teams': { get: operation('find_2') } }),
  );
  assert.equal(result.status, 1);
  assert.match(result.stderr, /GET \/teams/);
  assert.match(result.stderr, /find_1.*find_2/);
});

for (const [name, baseId, headId] of [
  ['既存 ID を stem とする枝番追加', 'find_1', 'find_1_1'],
  ['既存 ID を stem とする枝番除去', 'find_1_1', 'find_1'],
]) {
  test(`${name}を同一操作の変更として検出する`, t => {
    const result = run(t,
      document({ '/a': { get: operation(baseId) } }),
      document({ '/a': { get: operation(headId) } }),
    );
    assert.equal(result.status, 1);
    assert.match(result.stderr, /GET \/a/);
    assert.match(result.stderr, new RegExp(`${baseId}.*${headId}`));
  });
}

test('旧ルート消失後の同一ID移動は新規衝突として数えず通す', t => {
  const result = run(t,
    document({ '/a': { get: operation('find_1') }, '/b': { get: operation('find_2') } }),
    document({ '/moved': { get: operation('find_1') }, '/b': { get: operation('find_2') } }),
  );
  assert.equal(result.status, 0, result.stderr);
});

test('旧ルートを残す同一ID移動は head の正確な重複として検出する', t => {
  const result = run(t,
    document({ '/a': { get: operation('find_1') }, '/b': { get: operation('find_2') } }),
    document({
      '/a': { get: operation('find_1') },
      '/moved': { get: operation('find_1') },
      '/b': { get: operation('find_2') },
    }),
  );
  assert.equal(result.status, 1);
  assert.match(result.stderr, /operationId 重複: find_1 .*GET \/a.*GET \/moved/);
});

test('head の正確な operationId 重複を検出する', t => {
  const result = run(t,
    document({ '/teams': { get: operation('find') } }),
    document({ '/teams': { get: operation('find') }, '/members': { get: operation('find') } }),
  );
  assert.equal(result.status, 1);
  assert.match(result.stderr, /operationId 重複/);
  assert.match(result.stderr, /GET \/teams/);
  assert.match(result.stderr, /GET \/members/);
});

test('別stemへの改名、衝突メンバー削除、孤立した新規 _N は通す', t => {
  const result = run(t,
    document({
      '/teams': { get: operation('find_1') },
      '/members': { get: operation('find_2') },
      '/old': { get: operation('remove_1') },
    }),
    document({
      '/teams': { get: operation('rename_1') },
      '/members': { get: operation('find_2') },
      '/new': { get: operation('solo_1') },
    }),
  );
  assert.equal(result.status, 0, result.stderr);
});

test('比較不能な JSON は成功扱いにしない', t => {
  const result = run(t, '{', document({ '/teams': { get: operation('find') } }));
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /比較不能/);
});

test('paths が配列の JSON は比較不能として失敗する', t => {
  const result = run(t, JSON.stringify({ openapi: '3.0.0', paths: [] }), document({ '/teams': { get: operation('find') } }));
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /比較不能/);
});

test('path metadata は操作として扱わない', t => {
  const base = document({
    'x-generator-metadata': { get: operation('find_1') },
    '/teams': { parameters: [{ name: 'id', in: 'query' }], get: operation('find_1') },
  });
  const head = document({
    'x-generator-metadata': { get: operation('find_1') },
    '/teams': { summary: 'metadata only', parameters: [{ name: 'id', in: 'query' }], get: operation('find_1') },
  });
  const result = run(t, base, head);
  assert.equal(result.status, 0, result.stderr);
});

test('workflow は常時、event base blob と checkout 済み OpenAPI を照合する', () => {
  const workflow = readFileSync(new URL('../.github/workflows/openapi-drift-check.yml', import.meta.url), 'utf8');
  assert.match(workflow, /name: Check OpenAPI operationId consistency/);
  assert.match(workflow, /git show "\$\{BASE_SHA\}:docs\/openapi\.json"/);
  assert.match(workflow, /BASE_SHA.*\^\[0-9a-fA-F\]\{40\}\$/);
  assert.match(workflow, /--head docs\/openapi\.json/);
  assert.doesNotMatch(workflow, /Check OpenAPI operationId consistency[\s\S]{0,300}if: steps\.changes/);
});
