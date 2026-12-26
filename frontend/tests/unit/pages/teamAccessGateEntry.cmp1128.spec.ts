// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, type Component } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

/**
 * CMP-261010-1128 AC-1128-30 (c)・AC-1128-40（FE 試練）: チームの非シェル（子自身の詳細拒否）の結合。
 * useTeamAccessGate が notFound になったページで、入口判定の部品 ScopeDeniedEntry（実物）が入口カードを出すまでを通す。
 *
 * - (c) ではゲートが詳細を取って拒否を確定済み。詳細 GET（getTeam）は 1 回だけで、ScopeDeniedEntry は詳細を取り直さない
 *   （useApi への GET /api/v1/teams/a が 0 回）。入口 GET は 1 回。
 * - ゲートが ok の後に本文 API だけが拒否された（閲覧できる所属者・APPROVED のサポーター）ときは、入口・状態を呼ばない。
 * - 対象は AC-1128-30 が名指しする budget.vue・analytics.vue。117 件全部の置き換えは teamAccessGateAll.spec.ts。
 */
const mocks = vi.hoisted(() => ({
  getTeam: vi.fn(),
  resolve: vi.fn(),
  navigate: vi.fn(),
  handleApiError: vi.fn(),
  api: vi.fn(),
  route: {
    path: '/teams/a/x',
    query: {},
    hash: '',
    params: new Proxy({} as Record<string, string>, { get: (_t, k) => (k === 'slug' ? 'a' : '1') }),
  },
}))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, tn: (key: string) => key, locale: { value: 'ja' } }))
mockNuxtImport('useErrorReport', () => () => ({ capture: vi.fn(), captureQuiet: vi.fn() }))
mockNuxtImport('useHead', () => () => undefined)
mockNuxtImport('useScopeNotFound', () => () => ({
  notFound: { value: false }, markIfDenied: () => true, markDenied: () => undefined, reset: () => undefined,
}))
mockNuxtImport('useRouter', () => () => ({ push: vi.fn(), replace: vi.fn(), back: vi.fn() }))
mockNuxtImport('useRoute', () => () => mocks.route)
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.handleApiError, getFieldErrors: () => ({}) }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: mocks.resolve }))
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), info: vi.fn(), warn: vi.fn(), error: vi.fn() }))
mockNuxtImport('useApi', () => () => Object.assign(mocks.api, { raw: mocks.api }))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => true))
mockNuxtImport('useAuthStore', () => () => ({ isAuthenticated: true }))
mockNuxtImport('usePageViewBeacon', () => () => ({ sendBeacon: vi.fn() }))
vi.mock('primevue/usetoast', () => ({ useToast: () => ({ add: vi.fn() }) }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: vi.fn() }) }))

const pageModules = import.meta.glob<{ default: Component }>('../../../app/pages/teams/*/**/*.vue')
const loaderOf = (file: string) => {
  const key = Object.keys(pageModules).find(k => k.endsWith('/pages/teams/[slug]/' + file))
  if (!key) throw new Error('page not found: ' + file)
  return pageModules[key]!
}

const ButtonStub = {
  props: ['label', 'disabled', 'loading'],
  emits: ['click'],
  template: '<button type="button" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>',
}
const NotFoundStub = { template: '<div data-testid="scope-not-found" />' }

async function mountPage(file: string) {
  const page = (await loaderOf(file)()).default
  return mount(page, {
    shallow: true,
    global: {
      mocks: { $t: (key: string) => key, $route: mocks.route },
      plugins: [createPinia()],
      // 入口判定の部品とカードは実物で描く（浅いマウントの対象から外す）
      stubs: { ScopeDeniedEntry: false, SupporterEntryCard: false, SupporterPendingCancelCard: false, Button: ButtonStub, ScopeNotFound: NotFoundStub },
    },
  })
}

const denied = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, response: { status } })
const path = (c: unknown[]) => String(c[0]).split('?')[0]!
const callsTo = (p: string) => mocks.api.mock.calls.filter(c => path(c) === p).length
const supporterCalls = () => mocks.api.mock.calls.filter(c => /\/(supporter-entry|follow\/status|follow)$/.test(path(c)))

beforeEach(() => {
  vi.clearAllMocks()
  setActivePinia(createPinia())
  mocks.resolve.mockResolvedValue({ status: 'NOT_FOUND' })
  mocks.api.mockImplementation(async (url: unknown) => {
    const p = String(url).split('?')[0]
    if (p === '/api/v1/teams/a/supporter-entry') return { data: { scopeType: 'TEAM', name: 'Hidden Team', followStatus: 'NONE' } }
    if (p === '/api/v1/teams/a/follow/status') return { data: { status: 'NONE' } }
    // 本文 API は拒否（ゲート ok の後の本文だけの拒否を再現する）
    throw denied(403)
  })
})

describe.each(['budget.vue', 'analytics.vue'])('%s（経路 (c)）', (file) => {
  it('詳細 403 → 入口カード。詳細 GET は 1 回だけ（取り直さない）、入口 GET は 1 回', async () => {
    mocks.getTeam.mockRejectedValue(denied(403))
    const wrapper = await mountPage(file)
    await flushPromises()

    expect(wrapper.find('[data-testid="supporter-entry-card"]').text()).toContain('Hidden Team')
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
    expect(callsTo('/api/v1/teams/a')).toBe(0)
    expect(callsTo('/api/v1/teams/a/supporter-entry')).toBe(1)
  })

  it('詳細 404 → 入口 404・状態 NONE なら見つかりません（入口・状態を各 1 回）', async () => {
    mocks.getTeam.mockRejectedValue(denied(404))
    mocks.api.mockImplementation(async (url: unknown) => {
      const p = String(url).split('?')[0]
      if (p === '/api/v1/teams/a/follow/status') return { data: { status: 'NONE' } }
      throw denied(404)
    })
    const wrapper = await mountPage(file)
    await flushPromises()

    expect(callsTo('/api/v1/teams/a/supporter-entry')).toBe(1)
    expect(callsTo('/api/v1/teams/a/follow/status')).toBe(1)
    expect(wrapper.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(mocks.getTeam).toHaveBeenCalledTimes(1)
  })

  it('ゲート ok の後に本文 API だけが拒否されても、入口・状態を呼ばない（対照: 詳細 403 では呼ぶ）', async () => {
    mocks.getTeam.mockResolvedValue({ data: { id: 'a', numericId: 42 } })
    const ok = await mountPage(file)
    await flushPromises()
    expect(supporterCalls()).toEqual([])
    expect(ok.find('[data-testid="supporter-entry-card"]').exists()).toBe(false)
    ok.unmount()

    vi.clearAllMocks()
    mocks.getTeam.mockRejectedValue(denied(403))
    const deniedPage = await mountPage(file)
    await flushPromises()
    expect(callsTo('/api/v1/teams/a/supporter-entry')).toBe(1)
    expect(deniedPage.find('[data-testid="supporter-entry-card"]').exists()).toBe(true)
  })
})
