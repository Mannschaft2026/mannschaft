import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, ref } from 'vue'
import { createMemoryHistory, createRouter, isNavigationFailure, NavigationFailureType, type RouteLocationNormalized } from 'vue-router'
import { flushPromises } from '@vue/test-utils'
import orgRoleGuard from '~/middleware/org-role-guard'
import confirmableGuard from '~/middleware/confirmable-notification-guard'
import stampGeneration from '~/middleware/00.admin-navigation-generation.global'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261010-1128（FE 検分 H1）: 失効した遷移のミドルウェア判定は、共有の拒否状態（deniedPath）を書き換えない。
 *
 * 本物の Vue Router の遷移で本物のミドルウェアを走らせ、権限応答の順序を試験が握る。beforeEach の並びは
 * Nuxt のルーターと同じ（`page:loading:start` → 先頭のグローバルミドルウェアの世代刻印 → 名前付きミドルウェア）。
 * 組織 A の再判定（承認後の force 遷移）の応答待ちに組織 B へ移り、B が拒否と確定した後で A の応答が届く。
 */
type LoadResult = { ok: true } | { ok: false, error: unknown }
/** 出ている権限要求。結果（成否と権限の有無）は要求ごとに試験が決める。 */
const pending = vi.hoisted(() => [] as { slug: string, resolve: (result: unknown, allowed?: boolean) => void }[])
mockNuxtImport('useRoleAccess', () => (_type: string, slug: string) => {
  const allowed = ref(false)
  return {
    loadPermissions: () => new Promise(resolve => pending.push({
      slug,
      resolve: (result, allow = false) => {
        allowed.value = allow
        resolve(result)
      },
    })),
    isAdmin: computed(() => allowed.value),
    isScopeAdmin: computed(() => allowed.value),
    canManageConfirmable: computed(() => allowed.value),
  }
})

type Guard = (to: RouteLocationNormalized, from: RouteLocationNormalized) => unknown

function makeRouter(guard: Guard) {
  const nuxtApp = useNuxtApp()
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: defineComponent(() => () => h('div')) },
      { path: '/organizations/:slug/budget', component: defineComponent(() => () => h('div')) },
    ],
  })
  router.beforeEach(async (to, from) => {
    await nuxtApp.callHook('page:loading:start')
    if (to.path === '/') return
    await nuxtApp.runWithContext(() => (stampGeneration as unknown as Guard)(to, from))
    await nuxtApp.runWithContext(() => guard(to, from))
  })
  return router
}

async function respond(slug: string, result: LoadResult) {
  const index = pending.findIndex(p => p.slug === slug)
  expect(index, `${slug} の権限要求が出ていない`).toBeGreaterThanOrEqual(0)
  pending.splice(index, 1)[0]!.resolve(result)
  await flushPromises()
}

const A = '/organizations/a/budget'
const B = '/organizations/b/budget'
const failed = (status: number): LoadResult => ({ ok: false, error: Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status } }) })

beforeEach(() => {
  pending.length = 0
  const { setRouteDenied } = useScopeNotFound()
  setRouteDenied(A, false)
  setRouteDenied(B, false)
})

describe.each([
  ['org-role-guard', orgRoleGuard as unknown as Guard],
  ['confirmable-notification-guard', confirmableGuard as unknown as Guard],
])('%s: 失効した遷移の判定', (_name, guard) => {
  /** A を拒否と確定 → A の再判定（force）を保留 → B へ移り B を拒否と確定、まで進める。 */
  async function reevaluateAThenMoveToB() {
    const router = makeRouter(guard)
    await router.push('/')
    const first = router.push(A)
    await flushPromises()
    await respond('a', { ok: true })
    await first
    const again = router.replace({ path: A, force: true })
    await flushPromises()
    const toB = router.push(B)
    await flushPromises()
    await respond('b', { ok: true })
    await toB
    expect(useScopeNotFound().isRouteDenied(B)).toBe(true)
    return { router, again }
  }

  it.each([
    ['権限不足', { ok: true } as LoadResult],
    ['403', failed(403)],
    ['500（全画面エラーにもしない）', failed(500)],
  ])('遅れて届いた A の %s の応答は、B の拒否を消さない', async (_label, late) => {
    const { router, again } = await reevaluateAThenMoveToB()
    const errors = vi.fn()
    router.onError(errors)

    await respond('a', late)

    expect(isNavigationFailure(await again, NavigationFailureType.cancelled)).toBe(true)
    expect(errors).not.toHaveBeenCalled()
    expect(router.currentRoute.value.path).toBe(B)
    expect(useScopeNotFound().isRouteDenied(B)).toBe(true)
  })

  it('同じパスの後発の判定（許可）を、先発の遅れた拒否で上書きしない', async () => {
    const router = makeRouter(guard)
    await router.push('/')
    const older = router.push(A)
    await flushPromises()
    const newer = router.push({ path: A, query: { r: '2' } })
    await flushPromises()
    // 後発（2 件目の要求）を先に許可で解決し、先発はその後で拒否にする
    expect(pending).toHaveLength(2)
    pending.pop()!.resolve({ ok: true }, true)
    await flushPromises()
    expect(await newer).toBeUndefined()
    const state = useScopeNotFound()
    expect(state.isRouteDenied(A)).toBe(false)

    await respond('a', failed(403))
    expect(isNavigationFailure(await older, NavigationFailureType.cancelled)).toBe(true)

    expect(state.isRouteDenied(A)).toBe(false)
  })
})
