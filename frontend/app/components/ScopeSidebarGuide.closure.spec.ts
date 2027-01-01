import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { warmUpScopeRoute } from '../../tests/unit/helpers/scopeRoute'

// 陣 A4-7 T12（CMP-261217-2355）: サイドバーのガイドの項目名は、開放中だけ「使い方・料金・上限」とし、
// 閉鎖中・未取得・取得失敗では範囲外の語（料金）を含まない閉鎖用の名前にする。項目の識別（labelKey）は変えない。
const { apiMock, policyMock } = vi.hoisted(() => ({ apiMock: vi.fn(), policyMock: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => (url: string, ...args: unknown[]) => url.endsWith('/feature-display-policies') ? policyMock(url, ...args) : apiMock(url, ...args) }))
const TeamSidebar = (await import('./TeamSidebar.vue')).default
const OrganizationSidebar = (await import('./OrganizationSidebar.vue')).default
const { useFeatureFlagStore } = await import('~/stores/featureFlags')

beforeAll(warmUpScopeRoute, 30000)

let restoreLocale: () => Promise<void>
beforeAll(async () => {
  const { $i18n } = useNuxtApp()
  const initial = $i18n.locale.value
  restoreLocale = () => $i18n.setLocale(initial)
  await $i18n.setLocale('ja')
}, 60_000)
afterAll(() => restoreLocale())

beforeEach(() => {
  localStorage.clear()
  clearNuxtState('scope-feature-display-policies')
  policyMock.mockReset().mockResolvedValue({ data: { features: [] } })
  apiMock.mockReset().mockImplementation((url: string) => Promise.resolve(
    url.endsWith('/me/permissions') ? { data: { roleName: 'MEMBER', permissions: [] } } : { data: [] },
  ))
  useFeatureFlagStore().flags = {}
})

const SCOPES = [
  { name: 'チーム', scope: 'team', href: '/teams/guide-team/guide', key: 'teamSidebar.item.guide' },
  { name: '組織', scope: 'organization', href: '/organizations/guide-org/guide', key: 'orgSidebar.guide' },
] as const

async function guideLabel(target: typeof SCOPES[number]): Promise<string> {
  const wrapper = target.scope === 'team'
    ? await mountSuspended(TeamSidebar, { props: { teamId: 'guide-team' } })
    : await mountSuspended(OrganizationSidebar, { props: { orgId: 'guide-org' } })
  await flushPromises()
  return wrapper.get(`a[href="${target.href}"]`).text()
}

describe('サイドバーのガイドの項目名（範囲外の語）', () => {
  it.each(SCOPES)('$name: 開放中は従来の項目名を出す', async (scope) => {
    useFeatureFlagStore().closureState = 'open'
    expect(await guideLabel(scope)).toBe(useNuxtApp().$i18n.t(scope.key))
  })

  it.each(SCOPES.flatMap(scope => (['closed', 'unknown'] as const).map(state => ({ ...scope, state }))))(
    '$name: 閉鎖状態 $state では料金に触れない閉鎖用の項目名を出す', async (scope) => {
      useFeatureFlagStore().closureState = scope.state
      const label = await guideLabel(scope)
      expect(label).toBe(useNuxtApp().$i18n.t(`${scope.key}_closed`))
      expect(label).not.toMatch(/料金|有料|プラン/)
    })
})
