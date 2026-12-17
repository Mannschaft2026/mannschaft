/**
 * CMP-260902-1016 AC-7（Codex 4 回目検分 P2）: 発行者設定の編集中に、同じ画面のまま別スコープ（`?scope`・`?scopeId` が違う）へ
 * 戻る・進む等で遷移すると、ページキー（adminScopePageKey）が変わってフォームが作り直され、入力が失われる。
 * 同じルートレコードのクエリ変更では onBeforeRouteLeave が走らないため、未保存の確認を onBeforeRouteUpdate でも行う。
 * 拒否したら遷移を止める（ミドルウェア admin-scope-query の反映は遷移の確定時だけなので、current も変わらない）。
 *
 * モックは API 境界（useApi）、navigateTo、ルートガードの登録（コンポーネントが登録したガードを取り出して起こす）だけ。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import type { NavigationGuard, RouteLocationNormalized } from 'vue-router'

const { apiMock, updateGuards, leaveGuards } = vi.hoisted(() => ({
  apiMock: vi.fn(),
  updateGuards: [] as NavigationGuard[],
  leaveGuards: [] as NavigationGuard[],
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))
mockNuxtImport('navigateTo', () => vi.fn())
// 画面は vue-router 本体のガード登録関数を明示 import する（useAdminScopeUnsavedGuard。二重確認の防止）。
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  onBeforeRouteUpdate: (guard: NavigationGuard) => { updateGuards.push(guard) },
  onBeforeRouteLeave: (guard: NavigationGuard) => { leaveGuards.push(guard) },
}))

const ReceiptSettingsPage = (await import('~/pages/admin/receipt-settings.vue')).default

function route(query: Record<string, string>, path = '/admin/receipt-settings'): RouteLocationNormalized {
  return { path, fullPath: path, query, params: {}, meta: {}, matched: [] } as unknown as RouteLocationNormalized
}

async function settle() {
  for (let i = 0; i < 6; i++) await new Promise(r => setTimeout(r, 0))
}

function callGuard(guards: NavigationGuard[], to: RouteLocationNormalized, from: RouteLocationNormalized): unknown {
  const guard = guards.at(-1)
  if (!guard) throw new Error('guard not registered')
  return (guard as (to: RouteLocationNormalized, from: RouteLocationNormalized, next: () => void) => unknown)(to, from, () => {})
}

async function mountDirtyPage() {
  const wrapper = await mountSuspended(ReceiptSettingsPage)
  await settle()
  const input = wrapper.find('input[maxlength="200"]')
  expect(input.exists()).toBe(true)
  await input.setValue('書きかけの発行者名')
  await settle()
  return wrapper
}

/** 確認ダイアログ（window.confirm）の応答を差し替える。 */
function stubConfirm(answer: boolean) {
  const spy = vi.fn(() => answer)
  window.confirm = spy
  return spy
}

const FROM = route({ scope: 'organizations', scopeId: '7' })
const TO_OTHER_SCOPE = route({ scope: 'organizations', scopeId: '8' })

beforeEach(() => {
  updateGuards.length = 0
  leaveGuards.length = 0
  useOrganizationStore().$reset()
  useOrganizationStore().myOrganizations = [{ id: 7, slug: 'org-a', role: 'ADMIN' }] as never
  useScopeStore().setOrganizationScope(7, 'org-a')
  apiMock.mockReset().mockImplementation((url: string) => {
    if (url.startsWith('/api/v1/admin/receipt-settings') || url.includes('receipt-settings')) {
      return Promise.resolve({ data: { issuerName: '既存の発行者', nextReceiptNumber: 1 } })
    }
    return Promise.resolve({ data: [] })
  })
})

describe('AC-7 Codex4 P2: 発行者設定の未保存の入力は、別スコープへのクエリ遷移でも確認する', () => {
  it('AC-7 Codex4 P2: 編集中に別スコープへ遷移しようとすると確認し、拒否したら遷移を止める（入力は残る）', async () => {
    const wrapper = await mountDirtyPage()
    const confirmSpy = stubConfirm(false)
    expect(callGuard(updateGuards, TO_OTHER_SCOPE, FROM)).toBe(false)
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect((wrapper.find('input[maxlength="200"]').element as HTMLInputElement).value).toBe('書きかけの発行者名')
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '7' })
  })

  it('AC-7 Codex4 P2: 種別だけ違うスコープ（組織 7 → チーム 7）への遷移でも確認する', async () => {
    await mountDirtyPage()
    const confirmSpy = stubConfirm(false)
    expect(callGuard(updateGuards, route({ scope: 'teams', scopeId: '7' }), FROM)).toBe(false)
    expect(confirmSpy).toHaveBeenCalledTimes(1)
  })

  it('AC-7 Codex4 P2: 確認で了承したら遷移を許す', async () => {
    await mountDirtyPage()
    const confirmSpy = stubConfirm(true)
    expect(callGuard(updateGuards, TO_OTHER_SCOPE, FROM)).not.toBe(false)
    expect(confirmSpy).toHaveBeenCalledTimes(1)
  })

  it('AC-7 Codex4 P2: スコープが変わらないクエリ変更（ページは作り直されない）では確認しない', async () => {
    await mountDirtyPage()
    const confirmSpy = stubConfirm(false)
    expect(callGuard(updateGuards, route({ scope: 'organizations', scopeId: '7', tab: 'x' }), FROM)).not.toBe(false)
    expect(confirmSpy).not.toHaveBeenCalled()
  })

  it('AC-7 Codex4 P2: 未編集なら別スコープへの遷移でも確認しない', async () => {
    await mountSuspended(ReceiptSettingsPage)
    await settle()
    const confirmSpy = stubConfirm(false)
    expect(callGuard(updateGuards, TO_OTHER_SCOPE, FROM)).not.toBe(false)
    expect(confirmSpy).not.toHaveBeenCalled()
  })

  it('AC-7 Codex4 P2: 別の画面への離脱（onBeforeRouteLeave）の確認は従来どおり', async () => {
    await mountDirtyPage()
    const confirmSpy = stubConfirm(false)
    expect(callGuard(leaveGuards, route({}, '/dashboard'), FROM)).toBe(false)
    expect(confirmSpy).toHaveBeenCalledTimes(1)
  })
})
