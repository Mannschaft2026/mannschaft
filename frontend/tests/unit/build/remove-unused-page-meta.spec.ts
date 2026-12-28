// @vitest-environment node
import { expect, test } from 'vitest'
import { removeUnusedPageMetaImports } from '../../../scripts/remove-unused-page-meta.mjs'

test('未参照のページメタ import のみを削除する', () => {
  const input = `import { default as aMeta } from "/a.vue?macro=true";\nimport { default as bMeta } from "/b.vue?macro=true";\nexport default [{meta:bMeta || {}}]`
  const result = removeUnusedPageMetaImports(input)
  expect(result).toBe(`import { default as bMeta } from "/b.vue?macro=true";\nexport default [{meta:bMeta || {}}]`)
  expect(removeUnusedPageMetaImports(result)).toBe(result)
})

test('部分一致する識別子や通常 import を壊さず、動的参照を残す', () => {
  const input = `import { default as aMeta } from "/a.vue?macro=true";\nimport { default as aaMeta } from "/aa.vue?macro=true";\nimport ordinary from "/x.vue";\nexport default [aaMeta, ordinary]`
  expect(removeUnusedPageMetaImports(input)).toBe(`import { default as aaMeta } from "/aa.vue?macro=true";\nimport ordinary from "/x.vue";\nexport default [aaMeta, ordinary]`)
})

test('未知の形式は残し、繰り返し適用しても変わらない', () => {
  const input = `import unexpected from "/x.vue?macro=true";\nexport default []`
  const result = removeUnusedPageMetaImports(input)
  expect(result).toBe(input)
  expect(removeUnusedPageMetaImports(result)).toBe(result)
})
