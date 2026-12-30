/**
 * 試練（CMP-261226-0029 A-13）: 未所属の人が個別ページを直接開き、入口カードからサポーターになった直後に、
 * 再読み込みなしで枠のハンバーガーが出る。
 * モックは API 境界（useApi）だけ。枠・入口判定・useTeamAccessGate・useRoleAccess は本物を通す。
 * 組織は親シェル（pages/organizations/[slug].vue）が入口を描くので、親シェルごと枠に入れる。
 */
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, type Component } from 'vue'
import { signInForScopeRoute, warmUpScopeRoute } from '../helpers/scopeRoute'

vi.setConfig({ testTimeout: 30000 })

const { apiMock } = vi.hoisted(() => ({ apiMock: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => apiMock(url, ...args) }))

const TeamLayout = (await import('~/layouts/team.vue')).default
const OrganizationLayout = (await import('~/layouts/organization.vue')).default
const TeamSafetyPage = (await import('~/pages/teams/[slug]/safety.vue')).default
const OrganizationShell = (await import('~/pages/organizations/[slug].vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')
const { useTeamStore } = await import('~/stores/useTeamStore')
const { useOrganizationStore } = await import('~/stores/useOrganizationStore')

const TOGGLE = '[data-testid="scope-sidebar-toggle"]'
const APPLY = '[data-testid="supporter-entry-apply"]'
const REFRESH = '[data-testid="supporter-entry-refresh"]'

/** NONE → 申請で autoApprove なら APPROVED、そうでなければ PENDING */
let follow: 'NONE' | 'PENDING' | 'APPROVED'
let autoApprove: boolean
let permissionCalls: number
let failPermissionsAfterApproval: boolean
const httpError = (status: number) => Object.assign(new Error(`HTTP ${status}`), { statusCode: status, response: { status } })

beforeAll(warmUpScopeRoute, 30000)

beforeEach(() => {
  localStorage.clear()
  clearNuxtState()
  follow = 'NONE'
  autoApprove = true
  permissionCalls = 0
  failPermissionsAfterApproval = false
  apiMock.mockReset().mockImplementation(async (url: string, options?: { method?: string }) => {
    const approved = follow === 'APPROVED'
    if (url.endsWith('/me/permissions')) {
      permissionCalls++
      if (approved && failPermissionsAfterApproval) throw httpError(503)
      return { data: { roleName: approved ? 'SUPPORTER' : null, permissions: [], scopeAdmin: false, scopeAdminOrDeputy: false } }
    }
    if (url.endsWith('/follow') && options?.method === 'POST') {
      follow = autoApprove ? 'APPROVED' : 'PENDING'
      return { data: { status: follow } }
    }
    if (url.endsWith('/follow/status')) return { data: { status: follow } }
    if (url.endsWith('/supporter-entry')) return { data: { name: 'サンプル', followStatus: follow } }
    if (/\/(teams|organizations)\/sample$/.test(url)) {
      if (!approved) throw httpError(403)
      return { data: { numericId: 42, slug: 'sample', basicInfo: { name: 'サンプル' } } }
    }
    if (url.endsWith('/feature-display-policies')) return { data: { features: [] } }
    return { data: [] }
  })
  const flags = useFeatureFlagStore()
  flags.closureState = 'open'
  flags.publicLoaded = true
  useTeamStore().$reset()
  useOrganizationStore().$reset()
  signInForScopeRoute()
})

async function settle() {
  for (let i = 0; i < 8; i++) await flushPromises()
}

const BODY = '[data-testid="body"]'
/** 組織の子ページの代わり。実物と同じ契約（主 API の 403 を markIfDenied で親へ伝える）だけを持つ */
const OrganizationChild = defineComponent({
  setup() {
    const api = useApi()
    const { markIfDenied } = useScopeNotFound()
    const ok = ref(false)
    onMounted(async () => {
      try {
        await api('/api/v1/organizations/sample')
        ok.value = true
      }
      catch (e) { markIfDenied(e) }
    })
    return () => ok.value ? h('div', { 'data-testid': 'body' }) : null
  },
})

const CASES: [string, string, Component, Component][] = [
  ['チーム', '/teams/sample/safety', TeamLayout, TeamSafetyPage],
  ['組織', '/organizations/sample/safety', OrganizationLayout, OrganizationShell],
]

describe.each(CASES)('CMP-261226-0029 A-13: %s の個別ページで承認された直後の枠', (_, route, layout, page) => {
  async function mountPage() {
    const wrapper = await mountSuspended(layout, {
      route,
      slots: { default: () => h(page) },
      global: {
        stubs: {
          Drawer: { template: '<div><slot name="header" /><slot /></div>' },
          NuxtLayout: { template: '<div><slot /></div>' },
          NuxtPage: OrganizationChild,
          SafetyCheckPanel: { template: '<div data-testid="body" />' },
        },
      },
    })
    await settle()
    return wrapper
  }

  it('自動承認の申請で、本文と一緒にハンバーガーが出る', async () => {
    const wrapper = await mountPage()
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    await wrapper.get(APPLY).trigger('click')
    await settle()
    expect(wrapper.find(BODY).exists()).toBe(true)
    expect(wrapper.find(TOGGLE).exists()).toBe(true)
  })

  it('承認待ちの間は出ず、「状態を更新」で承認が分かったら出る', async () => {
    autoApprove = false
    const wrapper = await mountPage()
    await wrapper.get(APPLY).trigger('click')
    await settle()
    expect(permissionCalls).toBe(1)
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    follow = 'APPROVED'
    await wrapper.get(REFRESH).trigger('click')
    await settle()
    expect(wrapper.find(TOGGLE).exists()).toBe(true)
  })

  it('承認後の権限の取り直しに失敗したら、黙って消さずエラーと再試行を出す', async () => {
    failPermissionsAfterApproval = true
    const wrapper = await mountPage()
    await wrapper.get(APPLY).trigger('click')
    await settle()
    expect(wrapper.find(TOGGLE).exists()).toBe(false)
    failPermissionsAfterApproval = false
    await wrapper.get('[data-testid="scope-menu-load-error"] button').trigger('click')
    await settle()
    expect(wrapper.find(TOGGLE).exists()).toBe(true)
  })
})
