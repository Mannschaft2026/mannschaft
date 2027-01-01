// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { createMemoryHistory, createRouter, RouterLink } from 'vue-router'
import PrimeVue from 'primevue/config'
import en from '~/locales/en/common.json'
import { flushPromises, mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import AdminSettingsHub from './AdminSettingsHub.vue'

const state = vi.hoisted(() => ({
  role: 'ADMIN',
  scopeAdmin: undefined as boolean | undefined,
  shift: false,
  recruitment: true,
  loaded: true,
  closure: 'open' as 'open' | 'closed' | 'unknown',
  permissions: vi.fn(),
  loadFlags: vi.fn(),
  probe: vi.fn(),
  ensureNumericId: vi.fn(),
  teamModules: vi.fn(),
}))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: ref(state.role),
  isScopeAdmin: ref(state.scopeAdmin ?? state.role === 'ADMIN'),
  // クイック確認の資格（CMP-261020-1531。実体は BE の canManageConfirmable、旧 BE は isScopeAdmin か SEND_NOTIFICATION 付きの DEPUTY_ADMIN）
  canManageConfirmable: ref(state.scopeAdmin ?? state.role === 'ADMIN'),
  can: () => false,
  loadPermissions: state.permissions,
}))
// 管理メニュー化（CMP-260902-1016）で増えた依存。この spec の関心は設定 5 項目の導線・権限なので、API・ストア境界は空で固定する
// （/admin/* 項目・モジュール取得は AdminSettingsHub.menu.spec.ts が本物の経路で検証する）。
mockNuxtImport('useAlignedScopeNumericId', () => () => ({
  numericScopeId: ref(null),
  alignedNumericScopeId: ref(null),
  scopeName: ref(''),
  loadError: ref(null),
  ensureLoaded: state.ensureNumericId,
  align: () => {},
}))
mockNuxtImport('useScopeStore', () => () => ({
  current: { type: 'personal', id: null, name: '' },
  setTeamScope: vi.fn(),
  setOrganizationScope: vi.fn(),
}))
mockNuxtImport('useModuleApi', () => () => ({ getTeamModules: state.teamModules }))
mockNuxtImport('useOrganizationModuleApi', () => () => ({ getOrganizationModules: async () => [] }))
mockNuxtImport('useFeatureFlagStore', () => () => ({
  get closureState() {
    return state.closure
  },
  get publicLoaded() {
    return state.loaded
  },
  isEnabled: (key: string) => (key === 'FEATURE_RECRUITMENT_ENABLED' ? state.recruitment : state.shift),
  loadPublicFlags: state.loadFlags,
}))
mockNuxtImport('useScopeTabApi', () => () => ({ getAdminActionRequired: state.probe }))

async function mountHub(scopeType: 'team' | 'organization' = 'team') {
  const router = createRouter({ history: createMemoryHistory(), routes: [] })
  const wrapper = mount(AdminSettingsHub, {
    props: { scopeType, slug: 'sample' },
    global: {
      plugins: [
        router,
        PrimeVue,
        createI18n({
          legacy: false,
          locale: 'en',
          messages: { ja: {}, en, zh: {}, ko: {}, es: {}, de: {} },
        }),
      ],
      stubs: { NuxtLink: RouterLink, PageHeader: true },
    },
  })
  await flushPromises()
  return wrapper
}

describe('既存設定の集約ハブ', () => {
  beforeEach(() => {
    state.role = 'ADMIN'
    state.scopeAdmin = undefined
    state.shift = false
    state.recruitment = true
    state.loaded = true
    state.closure = 'open'
    state.permissions.mockReset().mockResolvedValue({ ok: true })
    state.loadFlags.mockReset().mockImplementation(async () => {
      state.loaded = true
    })
    state.probe.mockReset().mockRejectedValue({ statusCode: 403 })
    state.ensureNumericId.mockReset().mockResolvedValue({ ok: true })
    state.teamModules.mockReset().mockResolvedValue({ data: [] })
  })

  it('シフトOFFでもFAQ・公開設定・TODO設定へ到達でき、シフト直リンクは残さない', async () => {
    const wrapper = await mountHub()
    for (const path of ['faq-settings', 'public-settings', 'todo-status-labels']) {
      expect(wrapper.find(`a[href="/teams/sample/settings/${path}"]`).exists()).toBe(true)
    }
    expect(wrapper.find('a[href$="/shift"]').exists()).toBe(false)
  })

  it('戻るは history.back ではなく管理コンソールへの固定リンク（直接開いても外へ出ない）', async () => {
    const team = await mountHub()
    expect(team.find('page-header-stub').attributes('backto')).toBe('/teams/sample/admin')
    const org = await mountHub('organization')
    expect(org.find('page-header-stub').attributes('backto')).toBe('/organizations/sample/admin')
  })

  it('公開済みシフトは副管理者にも案内し、FAQ編集は案内しない', async () => {
    state.role = 'DEPUTY_ADMIN'
    state.shift = true
    const wrapper = await mountHub()
    expect(wrapper.find('a[href$="/shift"]').exists()).toBe(true)
    expect(wrapper.find('a[href$="/faq-settings"]').exists()).toBe(false)
    expect(wrapper.find('a[href$="/todo-status-labels"]').exists()).toBe(true)
  })

  it.each(['team', 'organization'] as const)(
    '実ロールがADMINなら%sの管理設定へ案内する（運営との兼任でも実ロールで判定し、追加確認APIは呼ばない）',
    async (scope) => {
      state.role = 'ADMIN'
      state.scopeAdmin = true
      const wrapper = await mountHub(scope)
      expect(wrapper.find('a[href$="/faq-settings"]').exists()).toBe(true)
      expect(wrapper.find('a[href$="/public-settings"]').exists()).toBe(true)
      if (scope === 'organization') {
        expect(wrapper.find('a[href$="/notification-credits"]').exists()).toBe(true)
      }
      expect(state.probe).not.toHaveBeenCalled()
    },
  )

  it.each(['team', 'organization'] as const)(
    '旧応答 roleName=SYSTEM_ADMIN 単独には%sのFAQ・公開設定を案内せず、兼任確認の追加APIも呼ばない（運営はテナント設定に触れない）',
    async (scope) => {
      state.role = 'SYSTEM_ADMIN'
      state.scopeAdmin = false
      state.shift = true
      state.loaded = false
      const wrapper = await mountHub(scope)
      expect(wrapper.find('a[href$="/faq-settings"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/public-settings"]').exists()).toBe(false)
      expect(wrapper.findAll('a')).toHaveLength(0)
      expect(state.probe).not.toHaveBeenCalled()
      expect(state.loadFlags).not.toHaveBeenCalled()
    },
  )

  it.each(['team', 'organization'] as const)(
    '実ロールがDEPUTY_ADMINの%sは副管理者向けリンクを表示する（兼任確認の追加APIは呼ばない）',
    async (scope) => {
      state.role = 'DEPUTY_ADMIN'
      state.scopeAdmin = false
      state.shift = true
      const wrapper = await mountHub(scope)
      expect(state.probe).not.toHaveBeenCalled()
      expect(wrapper.find('a[href$="/public-settings"]').exists()).toBe(true)
      expect(wrapper.find('a[href$="/faq-settings"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/notification-credits"]').exists()).toBe(false)
      expect(wrapper.find('a[href$="/todo-status-labels"]').exists()).toBe(scope === 'team')
    },
  )

  it('権限取得が503なら拒否と混同せずエラー表示にし、再試行で権限とフラグを再取得する', async () => {
    state.role = 'DEPUTY_ADMIN'
    state.scopeAdmin = false
    state.loaded = false
    state.permissions
      .mockResolvedValueOnce({ ok: false, error: { statusCode: 503 } })
      .mockResolvedValueOnce({ ok: true })
    const wrapper = await mountHub()
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(wrapper.findAll('a')).toHaveLength(0)
    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('a[href$="/public-settings"]').exists()).toBe(true)
    expect(state.permissions).toHaveBeenCalledTimes(2)
    expect(state.probe).not.toHaveBeenCalled()
    expect(state.loadFlags).toHaveBeenCalledTimes(1)
  })

  it('旧slugの権限取得の成功が遅れても、新slugの取得失敗（403を含む。本物の /me/permissions は未所属でも200で roleName=null を返すので403は通信側の異常）を上書きしない', async () => {
    state.role = 'DEPUTY_ADMIN'
    state.scopeAdmin = false
    let allowOld!: () => void
    const oldResult = new Promise<{ ok: true }>((resolve) => {
      allowOld = () => resolve({ ok: true })
    })
    state.permissions
      .mockImplementationOnce(() => oldResult)
      .mockResolvedValueOnce({ ok: false, error: { statusCode: 403 } })
    const wrapper = await mountHub()
    await wrapper.setProps({ slug: 'other' })
    await flushPromises()
    expect(wrapper.findAll('a')).toHaveLength(0)
    expect(wrapper.find('a[href$="/todo-status-labels"]').exists()).toBe(false)
    allowOld()
    await flushPromises()
    expect(wrapper.findAll('a')).toHaveLength(0)
    expect(wrapper.find('a[href$="/todo-status-labels"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(state.probe).not.toHaveBeenCalled()
  })

  it('組織の副管理者へADMIN限定のFAQ・通知クレジット・TODO設定を案内しない', async () => {
    state.role = 'DEPUTY_ADMIN'
    const wrapper = await mountHub('organization')
    expect(wrapper.find('a[href$="/public-settings"]').exists()).toBe(true)
    expect(wrapper.findAll('a')).toHaveLength(1)
    expect(state.loadFlags).not.toHaveBeenCalled()
  })

  it.each(['MEMBER', 'GUEST'])(
    'スコープ管理権限のない%sには設定リンクを表示しない',
    async (role) => {
      state.role = role
      const wrapper = await mountHub()
      expect(wrapper.findAll('a')).toHaveLength(0)
    },
  )

  it('権限取得失敗を空と偽らず、再試行で設定一覧を復旧する', async () => {
    state.permissions.mockResolvedValueOnce({ ok: false, error: new Error('offline') })
    const wrapper = await mountHub()
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(wrapper.findAll('a')).toHaveLength(0)
    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('a[href$="/faq-settings"]').exists()).toBe(true)
  })

  it('フラグ取得失敗をOFFと偽らず、同じ処理の再試行で公開状態を反映する', async () => {
    state.loaded = false
    state.shift = true
    state.loadFlags.mockRejectedValueOnce(new Error('offline'))
    const wrapper = await mountHub()
    expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
    await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('a[href$="/shift"]').exists()).toBe(true)
  })

  // 先行リリース A4-2（CMP-261201-2347）: 閉鎖先（FAQ 設定・シフト設定）は閉鎖中・閉鎖状態が未取得なら案内しない。
  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s では閉鎖先の設定を案内せず、範囲内の設定は残す', async (closure) => {
    state.closure = closure
    state.shift = true
    const wrapper = await mountHub()
    expect(wrapper.find('a[href$="/faq-settings"]').exists()).toBe(false)
    expect(wrapper.find('a[href$="/shift"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/teams/sample/settings/public-settings"]').exists()).toBe(true)
    expect(wrapper.find('a[href="/teams/sample/settings/todo-status-labels"]').exists()).toBe(true)
  })

  describe('AC-10 Codex6 P3: 公開フラグ取得の待機中に別スコープへ移る・破棄されたら、古い loadPage は先へ進まない', () => {
    function deferFlags() {
      let release!: () => void
      const pending = new Promise<void>((resolve) => {
        release = () => {
          state.loaded = true
          resolve()
        }
      })
      state.loadFlags.mockImplementation(() => pending)
      return () => release()
    }

    it('AC-10 Codex6 P3: 待機中に別スコープへ移ると、旧 slug のモジュール取得と所属確認を始めない', async () => {
      state.loaded = false
      const release = deferFlags()
      const wrapper = await mountHub()
      await wrapper.setProps({ slug: 'other' })
      await flushPromises()
      release()
      await flushPromises()
      // 旧 slug（sample）のモジュール取得は始めない。所属確認（数値 ID）も現 slug の loadPage の 1 回だけ。
      expect(state.teamModules.mock.calls).toEqual([['other']])
      expect(state.ensureNumericId).toHaveBeenCalledTimes(1)
    })

    it('AC-10 Codex6 P3: 待機中にハブが破棄されたら、モジュール取得と所属確認を始めない', async () => {
      state.loaded = false
      const release = deferFlags()
      const wrapper = await mountHub()
      wrapper.unmount()
      release()
      await flushPromises()
      expect(state.teamModules).not.toHaveBeenCalled()
      expect(state.ensureNumericId).not.toHaveBeenCalled()
    })
  })
})
