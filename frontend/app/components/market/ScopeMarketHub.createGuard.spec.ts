// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import ScopeMarketHub from './ScopeMarketHub.vue'

/**
 * 市（ScopeMarketHub）の作成入口（CMP-261005-2105 ⑧）。AC-11 / AC-25。
 * 入口は無効表示のままでよいが、MANAGE_RECRUITMENTS が無ければ押しても作成画面へ遷移しない。
 */
const mocks = vi.hoisted(() => ({ push: vi.fn(), perms: [] as string[], adminOrDeputy: true }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRouter', () => () => ({ push: mocks.push }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: vi.fn().mockResolvedValue(1) }))
mockNuxtImport('useRecruitmentApi', () => () => ({
  listTeamListings: vi.fn().mockResolvedValue({ data: [] }),
  listOrganizationListings: vi.fn().mockResolvedValue({ data: [] }),
}))
// 作成入口は BE の募集管理の門の値（canManageRecruitments）で出し分ける（CMP-261217-1436）。
// 門の値を返さない旧 BE と同じく、MANAGE_RECRUITMENTS の保有を門の値とみなす。
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: ref(mocks.adminOrDeputy),
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  can: (p: string) => mocks.perms.includes(p),
  canManageRecruitments: ref(mocks.perms.includes('MANAGE_RECRUITMENTS')),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))

function mountHub(scopeType: 'team' | 'organization') {
  return mount(ScopeMarketHub, {
    props: { scopeType, scopeId: 'x' },
    global: {
      stubs: {
        PageHeader: true, LoadingBounce: true, DashboardEmptyState: true, RecruitmentParticipantManager: true,
        Button: {
          props: ['label', 'disabled'],
          emits: ['click'],
          template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
        },
      },
    },
  })
}

beforeEach(() => { vi.clearAllMocks(); mocks.perms = []; mocks.adminOrDeputy = true })

describe('ScopeMarketHub 作成入口（AC-11・AC-25）', () => {
  for (const scopeType of ['team', 'organization'] as const) {
    it(`${scopeType}: MANAGE_RECRUITMENTS 無しは入口が無効で、押しても作成画面へ遷移しない`, async () => {
      const w = mountHub(scopeType)
      await flushPromises()
      const entry = w.get(`[data-testid="market-${scopeType}-post-link"]`)
      expect(entry.attributes('disabled')).toBeDefined()
      await entry.trigger('click')
      ;(w.vm as unknown as { goToCreate: () => void }).goToCreate()
      expect(mocks.push).not.toHaveBeenCalled()
    })

    it(`${scopeType}: MANAGE_RECRUITMENTS 保有なら入口が有効で作成画面へ遷移する`, async () => {
      mocks.perms = ['MANAGE_RECRUITMENTS']
      const w = mountHub(scopeType)
      await flushPromises()
      const entry = w.get(`[data-testid="market-${scopeType}-post-link"]`)
      expect(entry.attributes('disabled')).toBeUndefined()
      await entry.trigger('click')
      expect(mocks.push).toHaveBeenCalledWith(expect.stringContaining('/recruitment-listings/new'))
    })
  }
})
