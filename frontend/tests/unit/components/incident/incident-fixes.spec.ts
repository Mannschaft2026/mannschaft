import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import IncidentCategoryManager from '~/components/incident/IncidentCategoryManager.vue'
import IncidentDetail from '~/components/incident/IncidentDetail.vue'
import IncidentList from '~/components/incident/IncidentList.vue'
import OrganizationIncidentsPage from '~/pages/organizations/[slug]/incidents.vue'
import TeamIncidentsPage from '~/pages/teams/[slug]/incidents.vue'

/** インシデントの既存不備の修正（CMP-261225-1443）。実 BE を通す確認は実機 spec で行う。 */
const { api, notice, confirmAction, role } = vi.hoisted(() => {
  const names = [
    'listIncidents', 'getIncident', 'reportIncident', 'updateIncident', 'deleteIncident', 'changeStatus',
    'assignIncident', 'listAssigneeCandidates', 'getComments', 'listCategories', 'createCategory',
    'updateCategory', 'deleteCategory',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
    confirmAction: vi.fn(),
    role: { isAdminOrDeputy: false, isMember: false },
  }
})
mockNuxtImport('useIncidentApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId: async () => 42 }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: async () => ({ data: { numericId: 42 } }) }))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: async () => '42' }))
mockNuxtImport('useRoleAccess', () => () => ({
  isAdminOrDeputy: ref(role.isAdminOrDeputy),
  isMember: ref(role.isMember),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (run: () => unknown) => { onMounted(run) },
}))

const STATUSES = ['REPORTED', 'ACKNOWLEDGED', 'IN_PROGRESS', 'RESOLVED', 'CONFIRMED', 'REOPENED', 'CLOSED']
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const incident = {
  id: 1, scopeType: 'TEAM', scopeId: '42', categoryId: null, title: '停電', description: null, status: 'REPORTED',
  priority: 'HIGH', slaDeadline: null, isSlaBreached: false, reportedBy: 1, workflowRequestId: null,
  createdAt: '2026-12-01T00:00:00', updatedAt: '2026-12-01T00:00:00', assignees: [],
}
const emptyPage = { data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } }
const candidates = [{ userId: 9, displayName: '佐藤' }, { userId: 10, displayName: '鈴木' }]
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, { props, global: { stubs: { Dialog: Overlay } } })
  await flushPromises()
}
const scope = { scopeType: 'TEAM', scopeId: '42' }
const buttons = (label: string) => wrapper!.findAll('button').filter((b) => b.text() === label)
async function click(label: string) {
  expect(buttons(label).length, label).toBeGreaterThan(0)
  await buttons(label)[0]!.trigger('click')
  await flushPromises()
}
const select = () => wrapper!.getComponent({ name: 'Select' })
async function choose(value: unknown) {
  select().vm.$emit('update:modelValue', value)
  select().vm.$emit('change', { value })
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const apiError = (status: number, code: string) => ({ status, data: { error: { code, message: 'x' } } })

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  role.isAdminOrDeputy = false
  role.isMember = false
  api.listIncidents.mockResolvedValue(emptyPage)
  api.getIncident.mockResolvedValue({ data: incident })
  api.getComments.mockResolvedValue({ data: [] })
  api.listCategories.mockResolvedValue({ data: [] })
  api.listAssigneeCandidates.mockResolvedValue({ data: candidates })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('報告とカテゴリ管理の出し分け', () => {
  it.each([[false, false], [true, false], [false, true], [true, true]])(
    'canReport=%s canManage=%s',
    async (canReport, canManage) => {
      await mount(IncidentList, { ...scope, canReport, canManage })
      expect(buttons('報告').length > 0).toBe(canReport)
      expect(buttons('カテゴリ管理').length > 0).toBe(canManage)
    },
  )

  it.each([
    ['チーム', TeamIncidentsPage],
    ['組織', OrganizationIncidentsPage],
  ])('%sのページ: 一般メンバーには報告だけを出し、SUPPORTER にはどちらも出さない', async (_, page) => {
    role.isMember = true
    await mount(page)
    expect(buttons('報告')).toHaveLength(1)
    expect(buttons('カテゴリ管理')).toHaveLength(0)
    wrapper!.unmount()
    role.isMember = false
    await mount(page)
    expect(buttons('報告')).toHaveLength(0)
    expect(buttons('カテゴリ管理')).toHaveLength(0)
  })
})

describe('状態', () => {
  it('絞り込みと変更の選択肢は7状態（OPEN なし）で、6言語の訳が出る', async () => {
    const { $i18n } = useNuxtApp()
    try {
      for (const lang of LANGS) {
        await $i18n.setLocale(lang)
        const page = JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales', lang, 'incident.json'), 'utf-8')).incident.page as Record<string, string>
        const labels = STATUSES.map((s) => page[`status_${s.toLowerCase()}`])
        expect(new Set(labels).size, lang).toBe(7)
        expect(page.status_open, lang).toBeUndefined()

        await mount(IncidentList, scope)
        const filter = select().props('options') as { label: string; value: string }[]
        expect(filter.map((o) => o.value)).toEqual(['', ...STATUSES])
        expect(filter.slice(1).map((o) => o.label)).toEqual(labels)
        wrapper!.unmount()

        await mount(IncidentDetail, { incidentId: 1, canManage: true })
        expect(text()).toContain(labels[0])
        await wrapper!.get('button .pi-sync').trigger('click')
        await flushPromises()
        const change = select().props('options') as { label: string; value: string }[]
        expect(change).toEqual(STATUSES.map((value, i) => ({ value, label: labels[i] })))
        wrapper!.unmount()
      }
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)

  it('「報告済み」で絞り込むと status=REPORTED を送る', async () => {
    await mount(IncidentList, scope)
    await choose('REPORTED')
    expect(api.listIncidents).toHaveBeenLastCalledWith('TEAM', 42, { status: 'REPORTED', page: 0, size: 20 })
  })
})

describe('担当者の割当', () => {
  async function openAssign() {
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    await click('担当者割当')
  }

  it('担当者がいなければ「未割り当て」を、一般の閲覧者にも出す', async () => {
    await mount(IncidentDetail, { incidentId: 1 })
    expect(wrapper!.get('[data-testid="incident-assignees"]').text()).toMatch(/担当者\s*未割り当て/)
  })

  it('候補を名前で選び、割当結果がすぐ本体に出る', async () => {
    api.assignIncident.mockResolvedValue({ data: { ...incident, assignees: [{ userId: 9, displayName: '佐藤' }] } })
    await openAssign()
    expect(api.listAssigneeCandidates).toHaveBeenCalledWith(1)
    expect(select().props('options')).toEqual(candidates)
    expect(select().props('filter')).toBe(true)
    await choose(9)
    await click('割当')
    expect(api.assignIncident).toHaveBeenCalledWith(1, { assigneeId: 9, assigneeType: 'USER' })
    expect(wrapper!.find('[role="dialog"]').exists()).toBe(false)
    expect(wrapper!.get('[data-testid="incident-assignees"]').text()).toContain('佐藤')
    expect(text()).not.toContain('未割り当て')
  })

  it('候補が0件なら、その旨を出す', async () => {
    api.listAssigneeCandidates.mockResolvedValue({ data: [] })
    await openAssign()
    expect(text()).toContain('割り当てられる担当者がいません')
    expect(wrapper!.findComponent({ name: 'Select' }).exists()).toBe(false)
  })

  it('候補の取得に失敗したら0件と区別して知らせ、再試行できる', async () => {
    api.listAssigneeCandidates.mockRejectedValueOnce(new Error('x'))
    await openAssign()
    expect(text()).toContain('担当者の候補を取得できませんでした')
    expect(text()).not.toContain('割り当てられる担当者がいません')
    await click('再試行')
    expect(select().props('options')).toEqual(candidates)
  })

  it('開き直す前の遅い応答で、新しい候補を上書きしない', async () => {
    let resolveOld: (value: unknown) => void = () => {}
    api.listAssigneeCandidates.mockReturnValueOnce(new Promise((r) => { resolveOld = r }))
    await openAssign()
    expect(wrapper!.find('[data-testid="incident-candidates-loading"]').exists()).toBe(true)
    await click('キャンセル')
    await click('担当者割当')
    resolveOld({ data: [{ userId: 99, displayName: '古い' }] })
    await flushPromises()
    expect(select().props('options')).toEqual(candidates)
  })

  it.each([
    [404, 'INCIDENT_008', 'この人は担当者にできません。所属していないか、担当できる役割ではありません'],
    [409, 'INCIDENT_011', 'この人はすでに担当者です'],
    [500, 'COMMON_999', '担当者の割り当てに失敗しました'],
  ])('割当が %i %s で失敗したときの通知', async (status, code, message) => {
    api.assignIncident.mockRejectedValue(apiError(status, code))
    await openAssign()
    await choose(9)
    await click('割当')
    expect(notice.error).toHaveBeenLastCalledWith(message)
    expect(notice.success).not.toHaveBeenCalled()
  })
})

describe('削除の確認', () => {
  it('インシデントは承諾するまで削除しない', async () => {
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    await click('削除')
    expect(api.deleteIncident).not.toHaveBeenCalled()
    const options = confirmAction.mock.lastCall![0]
    expect(options).toMatchObject({ header: '確認', acceptLabel: '削除', rejectLabel: 'キャンセル' })
    expect(options.message).toContain('停電')
    await options.onAccept()
    expect(api.deleteIncident).toHaveBeenCalledWith(1)
  })

  it('カテゴリは承諾するまで削除しない', async () => {
    api.listCategories.mockResolvedValue({ data: [{ id: 5, name: '設備', isActive: true }] })
    await mount(IncidentCategoryManager, { ...scope, visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.get('button .pi-trash').trigger('click')
    await flushPromises()
    expect(api.deleteCategory).not.toHaveBeenCalled()
    const options = confirmAction.mock.lastCall![0]
    expect(options.message).toContain('設備')
    await options.onAccept()
    expect(api.deleteCategory).toHaveBeenCalledWith(5)
  })
})
