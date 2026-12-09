import { beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, defineComponent, h, inject, provide, ref, type Ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamAudit from '~/pages/teams/[slug]/audit-logs.vue'
import OrgAudit from '~/pages/organizations/[slug]/audit-logs.vue'
import AdminAudit from '~/pages/admin/audit-logs.vue'

const state = vi.hoisted(() => ({ listAll: vi.fn(), listByTeam: vi.fn(), listByOrg: vi.fn() }))
mockNuxtImport('useAuditLogApi', () => () => state)
// チーム監査ログ画面は useTeamAccessGate（チーム詳細の可否判定）を通る。200 で ok にする
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 42, slug: 'sample' } }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'sample' } }))
mockNuxtImport('useRoleAccess', () => () => ({ roleResolved: ref(true), roleLoadFailed: ref(false), roleName: ref('ADMIN'), isScopeAdmin: ref(true), can: () => false, loadPermissions: vi.fn().mockResolvedValue({ ok: true }) }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => value }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
const rowKey = Symbol('row')
const TableStub = defineComponent({
  props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) { provide(rowKey, computed(() => props.value[0])); return () => h('div', slots.default?.()) },
})
const ColumnStub = defineComponent({
  setup(_, { slots }) { const row = inject<Ref<unknown>>(rowKey); return () => row?.value ? h('div', slots.body?.({ data: row.value })) : null },
})
const stubs = { DataTable: TableStub, Column: ColumnStub, PageHeader: true, Button: true, Select: true, Paginator: true, Badge: true }
const uuid = '12345678-1234-1234-1234-123456789abc'
const row = { id: 1, eventType: 'RECRUITMENT_NO_SHOW_WAIVED', teamId: 42, organizationId: 43, createdAt: '2026-11-20T00:00:00Z', metadata: JSON.stringify({ operationId: uuid, selectedCount: 1, outcome: 'CONTINUES' }) }
beforeEach(() => {
  state.listByTeam.mockResolvedValue({ data: [{ ...row, organizationId: null }], meta: { nextCursor: null, hasNext: false } })
  state.listByOrg.mockResolvedValue({ data: [{ ...row, teamId: null }], meta: { nextCursor: null, hasNext: false } })
  state.listAll.mockResolvedValue({ data: [{ ...row, organizationId: null }], meta: { total: 1 } })
})
describe('免除監査のwire文字列からのリンク', () => {
  for (const [name, page, path] of [
    ['TEAM', TeamAudit, `/scopes/TEAM/42/waiver-audit/${uuid}`],
    ['ORGANIZATION', OrgAudit, `/scopes/ORGANIZATION/43/waiver-audit/${uuid}`],
    ['SYSTEM', AdminAudit, `/system-admin/waiver-audit/${uuid}`],
  ] as const) {
    it(`${name}の一覧が実wire metadataから詳細へ進める`, async () => {
      const wrapper = await mountSuspended(page, { global: { stubs } })
      await flushPromises()
      expect(wrapper.find(`a[href="${path}"]`).exists()).toBe(true)
    })
  }
})
