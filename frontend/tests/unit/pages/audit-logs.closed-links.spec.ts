import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, ref } from 'vue'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import AdminAudit from '~/pages/admin/audit-logs.vue'
import OrgAudit from '~/pages/organizations/[slug]/audit-logs.vue'
import TeamAudit from '~/pages/teams/[slug]/audit-logs.vue'
import { GATE_ROUTE_MAP, type ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'

/**
 * 先行リリース A4-2 T4（CMP-261201-2347）: 監査ログの「免除」行から免除監査（範囲外）へのリンクは、
 * 閉鎖中・閉鎖状態が未取得のときは出さず種別名だけを表示し、閉鎖が開のときだけリンクにする。
 */
const OPERATION_ID = '123e4567-e89b-12d3-a456-426614174000'
const log = {
  id: 1,
  createdAt: '2026-12-01T00:00:00',
  userName: 'U',
  eventCategory: 'ADMIN',
  eventType: 'RECRUITMENT_NO_SHOW_WAIVED',
  metadata: JSON.stringify({ operationId: OPERATION_ID }),
  organizationId: 7,
  teamId: 5,
}

const api = vi.hoisted(() => ({ listAll: vi.fn(), listByTeam: vi.fn(), listByOrg: vi.fn() }))
mockNuxtImport('useAuditLogApi', () => () => api)
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => value }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'),
  error: ref(null),
  load: vi.fn(),
  onOk: (cb: () => void) => cb(),
}))
mockNuxtImport('useRoleAccess', () => () => ({
  roleResolved: ref(true),
  roleLoadFailed: ref(false),
  roleName: ref('ADMIN'),
  isScopeAdmin: computed(() => true),
  can: () => true,
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))

const stubs = { PageHeader: true, Select: true, Badge: true }
const LINK = 'a[href*="waiver-audit"]'

function setClosure(state: ClosureState) {
  const store = useFeatureFlagStore()
  store.closureState = state
  store.flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map((key) => [key, true]))
}

beforeEach(() => {
  api.listAll.mockResolvedValue({ data: [log], meta: { total: 1 } })
  api.listByTeam.mockResolvedValue({ data: [log], meta: { nextCursor: null, hasNext: false } })
  api.listByOrg.mockResolvedValue({ data: [log], meta: { nextCursor: null, hasNext: false } })
})

describe.each([
  { name: 'シスアド監査ログ', page: AdminAudit, href: `/system-admin/waiver-audit/${OPERATION_ID}` },
  { name: '組織の監査ログ', page: OrgAudit, href: `/scopes/ORGANIZATION/7/waiver-audit/${OPERATION_ID}` },
  { name: 'チームの監査ログ', page: TeamAudit, href: `/scopes/TEAM/5/waiver-audit/${OPERATION_ID}` },
])('$name の免除監査リンク', ({ page, href }) => {
  it.each<ClosureState>(['closed', 'unknown'])('閉鎖状態 %s ではリンクにせず種別名だけを表示する', async (state) => {
    setClosure(state)
    const wrapper = await mountSuspended(page, { global: { stubs } })
    await flushPromises()
    expect(wrapper.text()).toContain('RECRUITMENT_NO_SHOW_WAIVED')
    expect(wrapper.find(LINK).exists()).toBe(false)
  })

  it('閉鎖が開なら免除監査へのリンクにする', async () => {
    setClosure('open')
    const wrapper = await mountSuspended(page, { global: { stubs } })
    await flushPromises()
    expect(wrapper.find(`a[href="${href}"]`).exists()).toBe(true)
  })
})
