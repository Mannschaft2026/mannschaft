import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, ref, type Ref } from 'vue'
import type { RouteLocationNormalized } from 'vue-router'
import guard from '~/middleware/confirmable-notification-guard'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261124-0159 PR-F2d: 確認通知設定のルートガード（ADMIN / SEND_NOTIFICATION）の拒否は、
 * トースト・リダイレクト・全画面エラーではなく setRouteDenied で親シェルへ伝え、共通の「見つかりません」にする。
 *   CNG-1 権限情報が 403/404 → ルートを拒否（全画面エラーにしない）
 *   CNG-2 権限なし（ADMIN でも SEND_NOTIFICATION 保有者でもない）→ トースト・リダイレクトせず拒否
 *   CNG-3 ADMIN / SEND_NOTIFICATION 保有 → 通過し、以前の拒否を解除（既存の許可境界は維持）
 *   CNG-4 取得失敗（5xx・通信断）→ 503 fatal（拒否にしない）
 */
const navigate = vi.fn()
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigate(...args))

type LoadResult = { ok: true } | { ok: false, error: unknown }
let role: Ref<string | null>
let perms: Ref<string[]>
let loadResult: LoadResult
mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: async () => loadResult,
  // main（#5455）で判定は useRoleAccess.canManageConfirmable（ADMIN または SEND_NOTIFICATION）に集約された。
  canManageConfirmable: computed(() => role.value === 'ADMIN' || perms.value.includes('SEND_NOTIFICATION')),
}))

const path = '/teams/secret/settings/confirmable-notifications'
function route(): RouteLocationNormalized {
  return { path, fullPath: path, hash: '', params: { slug: 'secret' }, query: {}, name: undefined, matched: [], meta: {}, redirectedFrom: undefined }
}

let toastAdd: ReturnType<typeof vi.fn>
beforeEach(() => {
  navigate.mockReset()
  role = ref<string | null>(null)
  perms = ref<string[]>([])
  loadResult = { ok: true }
  useScopeNotFound().setRouteDenied(path, false)
  const nuxtApp = useNuxtApp()
  toastAdd = vi.fn()
  if (nuxtApp.$toast) (nuxtApp.$toast as { add: unknown }).add = toastAdd
  else nuxtApp.provide('toast', { add: toastAdd })
})

describe('confirmable-notification-guard: 拒否は ScopeNotFound に寄せる', () => {
  it.each([
    ['CNG-1 403', { statusCode: 403, response: { status: 403 } }],
    ['CNG-1 404', { statusCode: 404, response: { status: 404 } }],
  ])('%s: 全画面エラーを出さずルートを拒否する', async (_l, error) => {
    loadResult = { ok: false, error }
    await expect(guard(route(), route())).resolves.toBeUndefined()
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it.each([null, 'MEMBER', 'DEPUTY_ADMIN'])('CNG-2 %s（SEND_NOTIFICATION なし）: トースト・リダイレクトせず拒否する', async (value) => {
    role.value = value
    await guard(route(), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(true)
    expect(navigate).not.toHaveBeenCalled()
    expect(toastAdd).not.toHaveBeenCalled()
  })

  it('CNG-3 ADMIN: 通過し、以前の拒否を解除する', async () => {
    useScopeNotFound().setRouteDenied(path, true)
    role.value = 'ADMIN'
    await guard(route(), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
  })

  it('CNG-3 DEPUTY_ADMIN + SEND_NOTIFICATION: 通過する', async () => {
    role.value = 'DEPUTY_ADMIN'
    perms.value = ['SEND_NOTIFICATION']
    await guard(route(), route())
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
  })

  it.each([
    ['500', { statusCode: 500, response: { status: 500 } }],
    ['通信断', new Error('fetch failed')],
  ])('CNG-4 %s: 503 fatal で伝える（拒否にしない）', async (_l, error) => {
    loadResult = { ok: false, error }
    await expect(guard(route(), route())).rejects.toMatchObject({ statusCode: 503, fatal: true })
    expect(useScopeNotFound().isRouteDenied(path)).toBe(false)
  })
})
