import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Toast from 'primevue/toast'
import type { ToastServiceMethods } from 'primevue/toastservice'
import type { RouteLocationNormalized } from 'vue-router'
import toastProvider from '~/plugins/toast-provider.client'
import systemAdminMiddleware from '~/middleware/system-admin'
import adminConsoleMiddleware from '~/middleware/admin-console'
import featureGateMiddleware from '~/middleware/feature-gate.global'

/**
 * CMP-261013-0823: URL 直打ち（ハードロード）で拒否されたときも拒否理由のトーストが表示されること。
 *
 * ハードロードでは、初回のクライアント側ルートガードが app.vue の `<Toast>` の購読開始
 * （親 Suspense 解決後の mounted）より先に走る。PrimeVue の ToastService は購読者がいない間の
 * 通知を保持しないため、ガードが素の ToastService に add すると通知は消える。
 *
 * 根治は `plugins/toast-provider.client.ts` の一箇所に置いている: `$toast` は
 * `app:suspense:resolve` までの通知を保留し、`<Toast>` の購読開始後に配信する。
 * 各ガードは `$toast.add` を呼ぶだけでよく、ガードごとに onNuxtReady・setTimeout などで
 * 遅延させる必要は無い（遅延方法がガードごとに分かれると、遅延を忘れたガードだけ通知が消える）。
 *
 * 本 spec はハードロードの順序（ガード → `<Toast>` mount → `app:suspense:resolve`）を、
 * 実 provider・実 PrimeVue Toast で再現して各拒否ガードを検証する。
 *
 * AC-1 /system-admin 配下へのハードロード拒否で、拒否理由トーストが表示される
 * AC-2 admin-console（チーム/組織の管理コンソール）のハードロード拒否でも同じく表示される
 * AC-3 未公開機能（feature-gate）のハードロード拒否でも同じく表示される
 * AC-4 ガードはトーストの遅延を自前で行わない（遅延は provider に一本化されている）
 * AC-5 画面表示後（SPA 遷移）の拒否では保留せず即時に表示される（旧 system-admin-toast.spec.ts の内容を統合）
 */

const mockNavigateTo = vi.fn()
mockNuxtImport('navigateTo', () => (...args: unknown[]) => mockNavigateTo(...args))

const authStub = { isAuthenticated: true, isSystemAdmin: false, isPendingParentalConsent: false, loadFromStorage: () => {} }
mockNuxtImport('useAuthStore', () => () => authStub)

const flagStub = {
  publicLoaded: true,
  isEnabled: () => false,
  loadPublicFlags: async () => {},
}
mockNuxtImport('useFeatureFlagStore', () => () => flagStub)

mockNuxtImport('useRoleAccess', () => () => ({
  loadPermissions: async () => ({ ok: true }),
  isAdminOrDeputy: ref(false),
}))

function route(path: string, params: Record<string, string> = {}): RouteLocationNormalized {
  return { path, fullPath: path, params } as unknown as RouteLocationNormalized
}

describe('拒否ガードのトーストはハードロードでも表示される', () => {
  let nuxtApp: ReturnType<typeof useNuxtApp>
  let originalAdd: ToastServiceMethods['add']
  let originalHydrating: boolean
  let host: HTMLDivElement
  let unmountToast: (() => void) | undefined

  beforeEach(() => {
    nuxtApp = useNuxtApp()
    originalHydrating = nuxtApp.isHydrating ?? false
    // ハードロード直後と同じ「まだ <Toast> が購読していない」状態の provider を新しく作る。
    // 実 provider を通すので、保留 → app:suspense:resolve 後の配信まで本番と同じ経路になる。
    const provided = nuxtApp.vueApp.runWithContext(() => toastProvider(nuxtApp)) as
      | { provide: { toast: ToastServiceMethods } }
    originalAdd = nuxtApp.$toast.add
    nuxtApp.$toast.add = provided.provide.toast.add
    host = document.createElement('div')
    document.body.appendChild(host)
  })

  afterEach(async () => {
    unmountToast?.()
    unmountToast = undefined
    await flushPromises()
    host.remove()
    nuxtApp.$toast.add = originalAdd
    nuxtApp.isHydrating = originalHydrating
    mockNavigateTo.mockReset()
  })

  /** ガード実行後に app.vue の <Toast> が mount し、Suspense が解決する（ハードロードの順序）。 */
  async function finishInitialMount(): Promise<void> {
    const wrapper = await mountSuspended(Toast, { attachTo: host })
    unmountToast = () => wrapper.unmount()
    nuxtApp.isHydrating = false
    await nuxtApp.callHook('app:suspense:resolve')
    await flushPromises()
  }

  function alertText(): string {
    return [...document.querySelectorAll('[role="alert"]')].map(e => e.textContent ?? '').join('\n')
  }

  for (const hydrating of [true, false]) {
    const mode = hydrating ? 'SSR ハイドレーション' : 'クライアント描画'

    it(`(AC-1) /system-admin への直打ち拒否（${mode}）`, async () => {
      nuxtApp.isHydrating = hydrating
      const to = route('/system-admin/teams/deleted')
      await systemAdminMiddleware(to, to)
      expect(mockNavigateTo).toHaveBeenCalledWith('/dashboard')
      expect(alertText()).toBe('')

      await finishInitialMount()

      expect(alertText()).toContain(nuxtApp.$i18n.t('adminConsole.middleware.accessDeniedBody'))
    })

    it(`(AC-2) 管理コンソールへの直打ち拒否（${mode}）`, async () => {
      nuxtApp.isHydrating = hydrating
      const to = route('/teams/my-team/admin', { slug: 'my-team' })
      await adminConsoleMiddleware(to, to)
      expect(mockNavigateTo).toHaveBeenCalledWith('/teams/my-team')

      await finishInitialMount()

      // 拒否の理由は出さない（AC-0159-88 / CMP-261124-0159 PR-ALIC-FE ALIC-10）。実在する非公開チームと不在 slug で見え方を同じにする。
      expect(alertText()).toBe('')
    })

    it(`(AC-3) 未公開機能への直打ち拒否（${mode}）`, async () => {
      nuxtApp.isHydrating = hydrating
      const to = route('/shift')
      await featureGateMiddleware(to, to)
      expect(mockNavigateTo).toHaveBeenCalled()

      await finishInitialMount()

      expect(alertText()).toContain(nuxtApp.$i18n.t('featureGate.blocked.body'))
    })
  }

  it('(AC-5) 画面表示後の SPA 遷移での拒否は、次の mount を待たずにすぐ表示される', async () => {
    nuxtApp.isHydrating = false
    await finishInitialMount()
    const to = route('/system-admin/teams/deleted')
    await systemAdminMiddleware(to, to)
    await flushPromises()

    expect(alertText()).toContain(nuxtApp.$i18n.t('adminConsole.middleware.accessDeniedBody'))
  })

  it('(AC-4) ガードはトースト配信を自前で遅延させない（遅延は toast-provider に一本化）', () => {
    const dir = join(process.cwd(), 'app/middleware')
    const offenders = readdirSync(dir)
      .filter(name => name.endsWith('.ts') && !name.endsWith('.spec.ts'))
      .filter((name) => {
        const source = readFileSync(join(dir, name), 'utf8')
        return /\$toast/.test(source) && /onNuxtReady|setTimeout|requestIdleCallback/.test(source)
      })
    expect(offenders).toEqual([])
  })
})
