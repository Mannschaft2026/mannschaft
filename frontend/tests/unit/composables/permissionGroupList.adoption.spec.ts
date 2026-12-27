/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 書き込みの結果待ちの印とロックは、一覧の応答が画面に採用された（要求番号・表示版の
 * 検査をすべて通って反映した）ときにだけ解除する。取得が成功しても、捨てた応答では解除しない。
 */
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'
import {
  resetViewWriteLocks,
  useViewWriteOperations,
  viewTargetKeys,
  viewWriteRegistrySizes,
} from '~/composables/useViewWriteOperations'
import type { Viewed } from '~/composables/useExtendedScopeView'
import { apiError } from '../helpers/extendedScopeApi'

mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getAnonymousFlags: vi.fn(async () => [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }]),
  getPublicFlags: vi.fn(),
}))

type Answer = Viewed<{ data: number[] }>
const requests: { resolve: (view: 'OPEN' | 'CLOSED') => void, reject: () => void }[] = []
const fetcher = () => new Promise<Answer>((resolve, reject) => {
  requests.push({
    resolve: view => resolve({ view, data: { data: [1] } }),
    reject: () => reject(apiError(500, 'COMMON_999')),
  })
})

async function mountList() {
  const scope = { type: 'team', id: 1 } as const
  const scopes = () => ['team#1:groups']
  let list!: ReturnType<typeof usePermissionGroupList<number>>
  let duplicate!: () => Promise<void>
  await mountSuspended(defineComponent({
    setup() {
      list = usePermissionGroupList<number>(fetcher, () => true, scopes)
      const writes = useViewWriteOperations({
        reloading: () => false, reloadSince: async () => 'failed', scope: () => scope, listScopes: scopes,
      })
      duplicate = () => writes.run({
        target: viewTargetKeys.duplicate(scope, 1), hold: 'write', effect: { kind: 'groupDuplicate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => 'target',
        write: async () => { throw apiError(503, 'COMMON_999') }, onSuccess: () => {}, onFailure: () => {},
      })
      return () => h('div')
    },
  }))
  await duplicate()
  await flushPromises()
  expect(viewWriteRegistrySizes().locks).toBe(1)
  // 書き込みの完了の通知で始まった取得は、以後の取得に追い越させる。
  requests.length = 0
  return list
}
async function answer(index: number, view: 'OPEN' | 'CLOSED' | 'error') {
  if (view === 'error') requests[index]!.reject()
  else requests[index]!.resolve(view)
  await flushPromises()
}

beforeEach(() => {
  resetViewWriteLocks()
  requests.length = 0
  useFeatureFlagStore().closureState = 'closed'
})

describe('一覧の応答の採用と、結果待ちのロックの解除', () => {
  it('採用した応答は解除する', async () => {
    const list = await mountList()
    void list.load()
    await answer(0, 'CLOSED')
    expect(viewWriteRegistrySizes().locks).toBe(0)
  })

  it('後の要求に追い越された応答は、後の要求が失敗しても解除しない', async () => {
    const list = await mountList()
    void list.load()
    void list.load()
    await answer(1, 'error')
    await answer(0, 'CLOSED')
    expect(viewWriteRegistrySizes().locks).toBe(1)
  })

  it('表示版が合わず採用しなかった応答は解除しない', async () => {
    const list = await mountList()
    void list.load()
    await answer(0, 'OPEN')
    await answer(1, 'OPEN')
    expect(list.loadFailed.value).toBe(true)
    expect(viewWriteRegistrySizes().locks).toBe(1)
  })

  it('画面の条件で取得を捨てた後に届いた応答は解除しない', async () => {
    const list = await mountList()
    void list.load()
    void list.refresh()
    await answer(0, 'CLOSED')
    expect(viewWriteRegistrySizes().locks).toBe(1)
    await answer(1, 'CLOSED')
    expect(viewWriteRegistrySizes().locks).toBe(0)
  })
})
