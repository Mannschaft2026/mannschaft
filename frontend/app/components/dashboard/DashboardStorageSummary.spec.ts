import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { reactive } from 'vue'
import DashboardStorageSummary from '~/components/dashboard/DashboardStorageSummary.vue'
import type { StorageScopeUsage } from '~/types/storage'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// 先行リリース A4-2: 既定は導線を出せる側。閉鎖中の挙動は専用ケースで切り替える。
// ストレージの画面（/settings/storage）は陣 A4-7 T15 で範囲外ルートにしたので、プラン一覧とは別に振る。
const routes = vi.hoisted(() => ({ available: true, storage: true }))
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: (to: string) => (to === '/settings/storage' ? routes.storage : routes.available),
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))

// 起動プラグインが実 API で閉鎖状態を書き換えないようにモックする
const getAnonymousFlags = vi.hoisted(() => vi.fn().mockResolvedValue([]))
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: vi.fn().mockResolvedValue([]),
  getAnonymousFlags,
}))

const getMyStorageUsage = vi.fn()
const handleApiError = vi.fn()
const { navigateTo } = vi.hoisted(() => ({ navigateTo: vi.fn() }))
const dashboardStore = reactive<{
  selectedTeamId: string | null
  selectedOrgId: string | null
  teamTabPage: number
  loadFromStorage: ReturnType<typeof vi.fn>
  loadTabs: ReturnType<typeof vi.fn>
}>({
  selectedTeamId: 'team-a',
  selectedOrgId: 'org-a',
  teamTabPage: 0,
  loadFromStorage: vi.fn(),
  loadTabs: vi.fn().mockResolvedValue(undefined),
})

mockNuxtImport('useI18n', () => () => ({
  t: (key: string, params?: Record<string, string>) => {
    if (params?.scope) return `${key}:${params.scope}`
    if (params?.percent) return `${key}:${params.percent}`
    return key
  },
}))
mockNuxtImport('useStorageUsageApi', () => () => ({ getMyStorageUsage }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useScopeDashboardStore', () => () => dashboardStore)
mockNuxtImport('useAuthStore', () => () => ({ isAuthenticated: false, loadFromStorage: vi.fn() }))
mockNuxtImport('navigateTo', () => navigateTo)

const stubs = {
  DashboardWidgetCard: { template: '<section><header><slot name="actions" /></header><slot /></section>' },
  NuxtLink: { template: '<a :href="to"><slot /></a>', props: ['to'] },
  Button: { template: '<button @click="$attrs.onClick"><slot />{{ label }}</button>', props: ['label'] },
  Message: { template: '<div><slot /></div>' },
  Skeleton: { template: '<div class="skeleton" />' },
  Dialog: { props: ['visible', 'header'], template: '<div v-if="visible" role="dialog" :aria-label="header"><h2>{{ header }}</h2><slot /></div>' },
}

function usage(scopeType: StorageScopeUsage['scopeType'], overrides: Partial<StorageScopeUsage> = {}): StorageScopeUsage {
  return {
    scopeType, scopeId: 1, scopeName: scopeType === 'PERSONAL' ? '個人' : scopeType === 'TEAM' ? 'Team Actual' : 'Organization Actual', slug: scopeType === 'TEAM' ? 'team-a' : scopeType === 'ORGANIZATION' ? 'org-a' : null,
    usedBytes: 80, fileCount: 1, includedBytes: 100, maxBytes: 100, usagePercent: 80, ...overrides,
  }
}

async function mountSummary() {
  const wrapper = await mountSuspended(DashboardStorageSummary, { attachTo: document.body, global: { stubs } })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  getMyStorageUsage.mockReset()
  handleApiError.mockReset()
  navigateTo.mockReset()
  dashboardStore.selectedTeamId = 'team-a'
  dashboardStore.selectedOrgId = 'org-a'
  routes.available = true
  routes.storage = true
  // 既存のケースは開放状態に固定する（閉鎖中の挙動は専用ケースで切り替える。陣 A4-7 T5）
  getAnonymousFlags.mockReset().mockResolvedValue([])
  useFeatureFlagStore().closureState = 'open'
})
afterEach(() => { document.body.innerHTML = '' })

describe('DashboardStorageSummary', () => {
  it('3スコープを1回のAPI呼出で表示し、選択slug切替に追随する', async () => {
    getMyStorageUsage.mockResolvedValue([usage('PERSONAL'), usage('TEAM'), usage('ORGANIZATION')])
    const wrapper = await mountSummary()
    expect(getMyStorageUsage).toHaveBeenCalledTimes(1)
    expect(wrapper.findAll('[data-testid^="storage-card-"]')).toHaveLength(3)
    expect(wrapper.get('[data-testid="storage-card-0"]').text()).toContain('80 B / 100 B')
    expect(wrapper.get('[data-testid="storage-card-0"] .text-amber-700')).toBeTruthy()
    expect(wrapper.get('[data-testid="storage-card-0"]').text()).toContain('scopeDashboard.storageSummary.personal')
    expect(wrapper.get('[data-testid="storage-card-0"]').text()).not.toContain('個人')
    expect(wrapper.get('[data-testid="storage-card-0"] [role="progressbar"]').attributes('aria-label')).toContain('scopeDashboard.storageSummary.personal')
    expect(wrapper.get('[data-testid="storage-card-1"] [role="progressbar"]').attributes('aria-label')).toContain('Team Actual')
    dashboardStore.selectedTeamId = 'other-team'
    await wrapper.vm.$nextTick()
    expect(wrapper.get('[data-testid="storage-card-1"]').text()).toContain('scopeDashboard.storageSummary.not_available')
    dashboardStore.selectedTeamId = '1'
    await wrapper.vm.$nextTick()
    expect(wrapper.get('[data-testid="storage-card-1"]').text()).not.toContain('scopeDashboard.storageSummary.not_available')
  })

  it('容量枠未設定・未選択・境界色・100%クランプを扱う', async () => {
    getMyStorageUsage.mockResolvedValue([
      usage('PERSONAL', { includedBytes: 0, usagePercent: 100 }),
      usage('TEAM', { usagePercent: 90 }),
      usage('ORGANIZATION', { usagePercent: 120 }),
    ])
    const wrapper = await mountSummary()
    expect(wrapper.text()).toContain('scopeDashboard.storageSummary.unconfigured')
    expect(wrapper.get('[data-testid="storage-card-0"]').find('[role="progressbar"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="storage-card-0"]').text()).not.toContain('100.0%')
    expect(wrapper.get('[data-testid="storage-card-1"] .text-red-600')).toBeTruthy()
    expect(wrapper.get('[data-testid="storage-card-2"] [role="progressbar"]').attributes('aria-valuenow')).toBe('100')
    expect(wrapper.get('[data-testid="storage-card-2"] [role="progressbar"]').attributes('aria-valuetext')).toContain('120.0')
    expect(wrapper.get('[data-testid="storage-card-2"] .text-red-600').text()).toContain('120.0%')
    dashboardStore.selectedOrgId = null
    await wrapper.vm.$nextTick()
    expect(wrapper.get('[data-testid="storage-card-2"]').text()).toContain('scopeDashboard.storageSummary.not_available')
  })

  it('API失敗時にインラインエラーと再試行を表示する', async () => {
    getMyStorageUsage.mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce([usage('PERSONAL')])
    const wrapper = await mountSummary()
    expect(handleApiError).toHaveBeenCalledOnce()
    expect(wrapper.find('[data-testid="storage-error"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="storage-retry"]').classes()).toContain('min-h-11')
    expect(wrapper.get('[data-testid="storage-retry"]').classes()).toContain('min-w-11')
    await wrapper.get('[data-testid="storage-retry"]').trigger('click')
    await flushPromises()
    expect(getMyStorageUsage).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-testid="storage-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="storage-card-0"]').exists()).toBe(true)
  })

  it('詳細リンクとレスポンシブ3列/1列構造を持つ', async () => {
    getMyStorageUsage.mockResolvedValue([])
    const wrapper = await mountSummary()
    expect(wrapper.get('a[href="/settings/storage"]')).toBeTruthy()
    expect(wrapper.html()).toContain('grid-cols-1')
    expect(wrapper.html()).toContain('md:grid-cols-3')
    expect(wrapper.get('a[href="/settings/storage"]').classes()).toContain('min-h-11')
  })

  it('通常カードはsettingsへ遷移し、警告カードはDialogとCTAを表示する', async () => {
    getMyStorageUsage.mockResolvedValue([
      usage('PERSONAL', { usagePercent: 89.9 }),
      usage('TEAM', { usagePercent: 90 }),
    ])
    const wrapper = await mountSummary()
    await wrapper.get('[data-testid="storage-card-0"]').trigger('click')
    expect(navigateTo).toHaveBeenCalledWith('/settings/storage')
    await wrapper.get('[data-testid="storage-card-1"]').trigger('click')
    expect(wrapper.get('[role="dialog"]').text()).toContain('scopeDashboard.storageSummary.warningTitle')
    expect(wrapper.get('[role="dialog"]').text()).toContain('Team Actual')
    await wrapper.get('[role="dialog"] button:last-child').trigger('click')
    expect(navigateTo).toHaveBeenCalledWith('/billing/plans')
  })

  it('閉鎖中（導線を出せない）は警告のダイアログにプラン一覧の CTA を出さず、ストレージ確認は残す', async () => {
    routes.available = false
    getMyStorageUsage.mockResolvedValue([
      usage('PERSONAL', { usagePercent: 89.9 }),
      usage('TEAM', { usagePercent: 90 }),
    ])
    const wrapper = await mountSummary()
    await wrapper.get('[data-testid="storage-card-1"]').trigger('click')
    const dialog = wrapper.get('[role="dialog"]').text()
    expect(dialog).toContain('scopeDashboard.storageSummary.checkStorage')
    expect(dialog).not.toContain('scopeDashboard.storageSummary.viewPlans')
  })

  it('ストレージの画面へ行けない（閉鎖表に当たる）ときは、詳細リンク・ストレージ確認を出さず、個人のカードを押しても遷移しない（陣 A4-7 T15）', async () => {
    routes.storage = false
    getMyStorageUsage.mockResolvedValue([
      usage('PERSONAL', { usagePercent: 10 }),
      usage('TEAM', { usagePercent: 90 }),
    ])
    const wrapper = await mountSummary()
    expect(wrapper.find('a[href="/settings/storage"]').exists()).toBe(false)
    await wrapper.get('[data-testid="storage-card-0"]').trigger('click')
    expect(navigateTo).not.toHaveBeenCalled()
    await wrapper.get('[data-testid="storage-card-1"]').trigger('click')
    const dialog = wrapper.get('[role="dialog"]').text()
    expect(dialog).not.toContain('scopeDashboard.storageSummary.checkStorage')
  })

  it('未設定容量は通常遷移し、カードはキーボード操作可能な44px領域を持つ', async () => {
    getMyStorageUsage.mockResolvedValue([usage('PERSONAL', { includedBytes: 0, usagePercent: 100 })])
    const wrapper = await mountSummary()
    const card = wrapper.get('[data-testid="storage-card-0"]')
    expect(card.element.tagName).toBe('BUTTON')
    expect(card.classes()).toContain('min-h-11')
    await card.trigger('keydown.enter')
    await card.trigger('click')
    expect(navigateTo).toHaveBeenCalledWith('/settings/storage')
  })
  describe('CMP-261006-0903 チーム名・組織名のカードはそのスコープの画面へ遷移する', () => {
    it('チームのカードは /settings/storage ではなくチーム画面へ遷移する', async () => {
      getMyStorageUsage.mockResolvedValue([usage('PERSONAL'), usage('TEAM'), usage('ORGANIZATION')])
      const wrapper = await mountSummary()
      await wrapper.get('[data-testid="storage-card-1"]').trigger('click')
      expect(navigateTo).toHaveBeenCalledTimes(1)
      expect(navigateTo).toHaveBeenCalledWith('/teams/team-a')
    })

    it('組織のカードは組織画面へ遷移する', async () => {
      getMyStorageUsage.mockResolvedValue([usage('PERSONAL'), usage('TEAM'), usage('ORGANIZATION')])
      const wrapper = await mountSummary()
      await wrapper.get('[data-testid="storage-card-2"]').trigger('click')
      expect(navigateTo).toHaveBeenCalledWith('/organizations/org-a')
    })

    it('slug が無いときは数値 ID でスコープ画面へ遷移する（/settings/storage へは倒さない）', async () => {
      getMyStorageUsage.mockResolvedValue([usage('TEAM', { slug: null, scopeId: 42 })])
      dashboardStore.selectedTeamId = '42'
      const wrapper = await mountSummary()
      await wrapper.get('[data-testid="storage-card-1"]').trigger('click')
      expect(navigateTo).toHaveBeenCalledWith('/teams/42')
    })

    it('個人のカードと、スコープ未選択のカードは従来どおり /settings/storage へ遷移する', async () => {
      getMyStorageUsage.mockResolvedValue([usage('PERSONAL')])
      const wrapper = await mountSummary()
      await wrapper.get('[data-testid="storage-card-0"]').trigger('click')
      await wrapper.get('[data-testid="storage-card-1"]').trigger('click')
      expect(navigateTo).toHaveBeenNthCalledWith(1, '/settings/storage')
      expect(navigateTo).toHaveBeenNthCalledWith(2, '/settings/storage')
    })
  })

  // 陣 A4-7 T5（CMP-261217-2355。AC-13）: 閉鎖中・未取得・取得失敗ではカードも使用量 API も 0
  describe('閉鎖中は隠す', () => {
    async function expectHidden() {
      getMyStorageUsage.mockResolvedValue([usage('PERSONAL')])
      const wrapper = await mountSummary()
      expect(wrapper.find('[data-testid="dashboard-storage-summary"]').exists()).toBe(false)
      expect(wrapper.find('a[href="/settings/storage"]').exists()).toBe(false)
      expect(getMyStorageUsage).not.toHaveBeenCalled()
    }

    it.each(['closed', 'unknown'] as const)('%s では描画も API 呼び出しもしない', async (state) => {
      useFeatureFlagStore().closureState = state
      await expectHidden()
    })

    it('閉鎖状態の取得に失敗したときは描画も API 呼び出しもしない', async () => {
      const store = useFeatureFlagStore()
      getAnonymousFlags.mockRejectedValueOnce(new Error('network'))
      await expect(store.refreshClosureState()).rejects.toThrow('network')
      expect(store.closureState).toBe('unknown')
      await expectHidden()
    })

    it('後から開放に確定したら 1 回取得して描き、閉鎖に変わったら消す', async () => {
      const store = useFeatureFlagStore()
      store.closureState = 'unknown'
      getMyStorageUsage.mockResolvedValue([usage('PERSONAL')])
      const wrapper = await mountSummary()
      expect(getMyStorageUsage).not.toHaveBeenCalled()
      store.closureState = 'open'
      await flushPromises()
      expect(getMyStorageUsage).toHaveBeenCalledTimes(1)
      expect(wrapper.find('[data-testid="storage-card-0"]').exists()).toBe(true)
      store.closureState = 'closed'
      await flushPromises()
      expect(wrapper.find('[data-testid="dashboard-storage-summary"]').exists()).toBe(false)
      expect(getMyStorageUsage).toHaveBeenCalledTimes(1)
    })
  })

  // Codex 検分 P2-2: 開放→閉鎖→再開放の間に残った古い要求の応答で、最新の表示を上書きしない
  describe('古い要求の応答を捨てる', () => {
    function deferred() {
      let resolve!: (value: StorageScopeUsage[]) => void
      let reject!: (error: Error) => void
      const promise = new Promise<StorageScopeUsage[]>((res, rej) => { resolve = res; reject = rej })
      return { promise, resolve, reject }
    }

    async function reopen() {
      const store = useFeatureFlagStore()
      const first = deferred()
      const second = deferred()
      getMyStorageUsage.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise)
      const wrapper = await mountSummary()
      store.closureState = 'closed'
      await flushPromises()
      store.closureState = 'open'
      await flushPromises()
      expect(getMyStorageUsage).toHaveBeenCalledTimes(2)
      return { wrapper, first, second }
    }

    it('古い成功で最新の使用量を上書きしない', async () => {
      const { wrapper, first, second } = await reopen()
      second.resolve([usage('PERSONAL', { usedBytes: 50 })])
      await flushPromises()
      first.resolve([usage('PERSONAL', { usedBytes: 10 })])
      await flushPromises()
      expect(wrapper.get('[data-testid="storage-card-0"]').text()).toContain('50 B / 100 B')
    })

    it('古い成功が先に届いても、最新の応答を待つ間は読み込み中のまま', async () => {
      const { wrapper, first } = await reopen()
      first.resolve([usage('PERSONAL', { usedBytes: 10 })])
      await flushPromises()
      expect(wrapper.find('[data-testid="storage-loading"]').exists()).toBe(true)
    })

    it('古い失敗はエラー表示にも通知にもしない', async () => {
      const { wrapper, first, second } = await reopen()
      second.resolve([usage('PERSONAL', { usedBytes: 50 })])
      await flushPromises()
      first.reject(new Error('network'))
      await flushPromises()
      expect(wrapper.find('[data-testid="storage-error"]').exists()).toBe(false)
      expect(handleApiError).not.toHaveBeenCalled()
      expect(wrapper.get('[data-testid="storage-card-0"]').text()).toContain('50 B / 100 B')
    })

    it('閉鎖中に届いた失敗は通知しない', async () => {
      const first = deferred()
      getMyStorageUsage.mockReturnValueOnce(first.promise)
      await mountSummary()
      useFeatureFlagStore().closureState = 'closed'
      await flushPromises()
      first.reject(new Error('network'))
      await flushPromises()
      expect(handleApiError).not.toHaveBeenCalled()
    })
  })
})
