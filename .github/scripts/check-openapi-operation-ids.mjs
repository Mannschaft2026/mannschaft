#!/usr/bin/env node

import { readFileSync } from 'node:fs';

const METHODS = new Set(['get', 'put', 'post', 'delete', 'options', 'head', 'patch', 'trace']);
const SUFFIX = /^(.*)_([0-9]+)$/;

function argument(name) {
  const index = process.argv.indexOf(name);
  return index === -1 ? undefined : process.argv[index + 1];
}

function load(label, file) {
  if (!file) throw new Error(`${label} のパスが指定されていません`);
  let value;
  try {
    value = JSON.parse(readFileSync(file, 'utf8'));
  } catch (error) {
    throw new Error(`${label} を読み取れません (${file}): ${error.message}`);
  }
  if (!value || typeof value !== 'object' || !value.paths || typeof value.paths !== 'object' || Array.isArray(value.paths)) {
    throw new Error(`${label} は OpenAPI の paths オブジェクトを持ちません (${file})`);
  }
  return value;
}

function operations(document) {
  const result = new Map();
  for (const [path, item] of Object.entries(document.paths)) {
    if (!path.startsWith('/')) continue;
    if (!item || typeof item !== 'object') continue;
    for (const [method, operation] of Object.entries(item)) {
      if (!METHODS.has(method.toLowerCase()) || !operation || typeof operation !== 'object') continue;
      if (typeof operation.operationId !== 'string' || operation.operationId.length === 0) continue;
      const key = `${method.toUpperCase()} ${path}`;
      result.set(key, { key, operationId: operation.operationId });
    }
  }
  return result;
}

function suffix(operationId) {
  const match = SUFFIX.exec(operationId);
  return match && match[1] ? { stem: match[1], number: match[2] } : undefined;
}

function report(lines) {
  if (lines.length === 0) return;
  console.error('OpenAPI operationId の整合性エラー:');
  for (const line of lines) console.error(`- ${line}`);
  process.exitCode = 1;
}

try {
  const base = operations(load('base OpenAPI', argument('--base')));
  const head = operations(load('head OpenAPI', argument('--head')));
  const failures = [];

  const exactIds = new Map();
  const baseExactIds = new Map();
  for (const operation of base.values()) {
    const group = baseExactIds.get(operation.operationId) ?? [];
    group.push(operation);
    baseExactIds.set(operation.operationId, group);
  }
  for (const operation of head.values()) {
    const group = exactIds.get(operation.operationId) ?? [];
    group.push(operation);
    exactIds.set(operation.operationId, group);
  }
  for (const [operationId, group] of exactIds) {
    if (group.length > 1) {
      failures.push(`operationId 重複: ${operationId} (${group.map(({ key }) => key).join(', ')})`);
    }
  }

  for (const [key, current] of head) {
    const previous = base.get(key);
    if (!previous || previous.operationId === current.operationId) continue;
    const oldSuffix = suffix(previous.operationId);
    const newSuffix = suffix(current.operationId);
    const oldStem = oldSuffix?.stem ?? previous.operationId;
    const newStem = newSuffix?.stem ?? current.operationId;
    if (
      (oldStem === newStem && (oldSuffix || newSuffix))
      || newSuffix?.stem === previous.operationId
      || oldSuffix?.stem === current.operationId
    ) {
      failures.push(`${key}: 同stem の _N operationId を変更しました (${previous.operationId} -> ${current.operationId})`);
    }
  }

  const suffixGroups = new Map();
  for (const operation of head.values()) {
    const parsed = suffix(operation.operationId);
    const stem = parsed?.stem ?? operation.operationId;
    const group = suffixGroups.get(stem) ?? [];
    group.push(operation);
    suffixGroups.set(stem, group);
  }
  for (const [key, current] of head) {
    const parsed = suffix(current.operationId);
    const previous = base.get(key);
    if (!parsed || previous?.operationId === current.operationId) continue;
    // 旧操作が消え、新規の操作へ完全な ID を一意に持ち越しただけなら、API 差分側に任せる。
    // 既存操作の ID 転用は previous があるため、この例外に入れない。
    if (!previous && baseExactIds.get(current.operationId)?.some(({ key: previousKey }) => !head.has(previousKey))) continue;
    const siblings = [
      ...(suffixGroups.get(parsed.stem) ?? []),
      ...(exactIds.get(parsed.stem) ?? []),
    ].filter(({ key: siblingKey }, index, all) =>
      siblingKey !== key && all.findIndex(({ key: knownKey }) => knownKey === siblingKey) === index,
    );
    if (siblings.length > 0) {
      failures.push(`${key}: 新規または変更された _N operationId ${current.operationId} が同stem兄弟と共存します (${siblings.map(({ key: siblingKey, operationId }) => `${siblingKey}: ${operationId}`).join(', ')})`);
    }
  }

  report(failures);
} catch (error) {
  console.error(`OpenAPI operationId の比較不能: ${error.message}`);
  process.exitCode = 2;
}
