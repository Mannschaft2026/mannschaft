import { describe, it, expect, afterEach } from 'vitest'
import { clearError, useError, useRouter } from '#imports'

/**
 * 先行リリース A4-1 T4（CMP-261201-2347）: 閉鎖が auth middleware より先に効くこと（マスター裁可 2）。
 *
 * AC-9 未ログインでログイン必須（`middleware: 'auth'`）の範囲外ページを直打ち → ログインさせず先に閉鎖表示。
 *
 * モックを使わず本物の router・ストア・middleware 群（グローバル＋ページの named）でナビゲーションする。
 * 対照として、閉鎖が「開」なら同じ遷移は auth が /login へ誘導することも確かめ、
 * 「auth が動かなかったから /login に行かなかった」のではないことを示す。
 */

const CLOSED_LOGIN_REQUIRED_PAGE = '/teams/sample-team/shifts'

afterEach(async () => {
  await clearError()
  useFeatureFlagStore().closureState = 'unknown'
  const router = useRouter()
  if (router.currentRoute.value.path !== '/') await router.replace('/')
})

describe('feature-gate の閉鎖と auth middleware の実行順', () => {
  it('前提: 対象ページは未ログインだと auth が /login へ誘導するページである（閉鎖が開のとき）', async () => {
    expect(useAuthStore().isAuthenticated).toBe(false)
    const flags = useFeatureFlagStore()
    flags.closureState = 'open'
    // 機能別キー（FEATURE_SHIFT_ENABLED）は未ログインでは判定せず auth に委ねる（従来どおり）。

    const router = useRouter()
    await router.push(CLOSED_LOGIN_REQUIRED_PAGE)

    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe(CLOSED_LOGIN_REQUIRED_PAGE)
  })

  it('(AC-9) 閉鎖が閉なら、未ログインでも /login へ行かず 404 の閉鎖表示になる', async () => {
    expect(useAuthStore().isAuthenticated).toBe(false)
    useFeatureFlagStore().closureState = 'closed'

    const router = useRouter()
    // fatal な createError はナビゲーションを中断して呼び出し元へ伝わる（Nuxt はこれを全画面エラーにする）。
    await expect(router.push(CLOSED_LOGIN_REQUIRED_PAGE)).rejects.toMatchObject({
      statusCode: 404,
      fatal: true,
      data: { reason: 'FEATURE_DISABLED' },
    })

    expect(router.currentRoute.value.path).not.toBe('/login')
    // Nuxt の router は fatal なエラーを showError に渡し、全画面のエラー表示（error.vue）にする。
    const shown = useError().value as { statusCode?: number, data?: unknown } | undefined
    expect(shown?.statusCode).toBe(404)
    expect(shown?.data).toEqual({ reason: 'FEATURE_DISABLED' })
  })
})
