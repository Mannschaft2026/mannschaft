import { beforeAll, beforeEach, afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import IncidentCategoryManager from '~/components/incident/IncidentCategoryManager.vue'
import IncidentDetail from '~/components/incident/IncidentDetail.vue'
import IncidentForm from '~/components/incident/IncidentForm.vue'
import IncidentList from '~/components/incident/IncidentList.vue'
import OrganizationIncidentsPage from '~/pages/organizations/[slug]/incidents.vue'
import TeamIncidentsPage from '~/pages/teams/[slug]/incidents.vue'

/** インシデントの状態遷移・履歴・編集導線・カテゴリの保存（F07.6）。 */
const { api, notice } = vi.hoisted(() => {
  const names = [
    'listIncidents', 'getIncident', 'reportIncident', 'updateIncident', 'deleteIncident', 'changeStatus',
    'assignIncident', 'getComments', 'getStatusHistories', 'listCategories', 'createCategory', 'updateCategory',
    'deleteCategory',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  }
})
mockNuxtImport('useIncidentApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId: async () => 42 }))
mockNuxtImport('useOrganizationNumericId', () => () => ({ resolveOrganizationNumericId: async () => '42' }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(false), loadPermissions: async () => {} }))
// ページは詳細を開いた URL（?incidentId=1）で描く。実際の遷移は公開状態の確認が挟まるため、経路の情報だけを差し替える。
mockNuxtImport('useRoute', () => () => ({ path: '/incidents', params: { slug: 'abc' }, query: { incidentId: '1' } }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: async () => ({ data: { numericId: 42 } }) }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'),
  error: ref(null),
  load: async () => {},
  onOk: (callback: () => void) => callback(),
}))

const STATUSES = ['REPORTED', 'ACKNOWLEDGED', 'IN_PROGRESS', 'RESOLVED', 'CONFIRMED', 'REOPENED', 'CLOSED']
const LABELS = ['報告済み', '受付済み', '対応中', '解決済み', '確認済み', '再オープン', 'クローズ']
const incident = {
  id: 1, scopeType: 'ORGANIZATION', scopeId: '42', categoryId: null, title: '停電', description: '配電盤',
  status: 'RESOLVED', priority: 'HIGH', slaDeadline: null, isSlaBreached: false, reportedBy: 1,
  workflowRequestId: null, createdAt: '2026-12-01T00:00:00', updatedAt: '2026-12-01T00:00:00',
  allowedTransitions: ['CONFIRMED', 'REOPENED'], canEdit: true,
}
const category = {
  id: 5, scopeType: 'ORGANIZATION', scopeId: '42', name: '設備', description: '建物', icon: 'pi pi-home',
  color: '#3B82F6', slaHours: 24, isActive: false, sortOrder: 1,
}
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, {
    props,
    global: { stubs: { Dialog: Overlay, PageHeader: true } },
  })
  await flushPromises()
}
async function openDialog(component: Component, props: Record<string, unknown> = {}) {
  await mount(component, { scopeType: 'ORGANIZATION', scopeId: '42', ...props, visible: false })
  await wrapper!.setProps({ visible: true })
  await flushPromises()
}
const buttons = (label: string) => wrapper!.findAll('button').filter((b) => b.text() === label)
async function click(label: string) {
  expect(buttons(label).length, label).toBeGreaterThan(0)
  await buttons(label)[0]!.trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const select = () => wrapper!.getComponent({ name: 'Select' })

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  api.listIncidents.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
  api.getIncident.mockResolvedValue({ data: incident })
  api.getComments.mockResolvedValue({ data: [] })
  api.getStatusHistories.mockResolvedValue({ data: [] })
  api.listCategories.mockResolvedValue({ data: [category] })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('状態の表示', () => {
  it('7値すべてが訳で出て、絞り込みは「すべて」+7値', async () => {
    api.listIncidents.mockResolvedValue({
      data: STATUSES.map((status, i) => ({
        id: i + 1, title: 'x', status, priority: 'LOW', slaDeadline: null, isSlaBreached: false, reportedBy: 1,
        createdAt: '2026-12-01T00:00:00',
      })),
      meta: { page: 0, size: 20, total: 7, totalPages: 1 },
    })
    await mount(IncidentList, { scopeType: 'ORGANIZATION', scopeId: '42' })
    for (const label of LABELS) expect(text()).toContain(label)
    for (const status of STATUSES) expect(text()).not.toContain(status)
    expect(select().props('options')).toEqual([
      { label: 'すべて', value: '' },
      ...STATUSES.map((value, i) => ({ label: LABELS[i], value })),
    ])
  })
})

describe('状態の変更と履歴', () => {
  it('canManage でなくても allowedTransitions だけを選べ、先頭が初期値になる', async () => {
    await mount(IncidentDetail, { incidentId: 1, canManage: false })
    expect(buttons('担当者割当')).toHaveLength(0)
    expect(buttons('削除')).toHaveLength(0)
    await click('ステータス変更')
    expect(select().props('options')).toEqual([
      { label: '確認済み', value: 'CONFIRMED' },
      { label: '再オープン', value: 'REOPENED' },
    ])
    expect(select().props('modelValue')).toBe('CONFIRMED')
  })

  it('allowedTransitions が空なら、管理者にも変更ボタンを出さない', async () => {
    api.getIncident.mockResolvedValue({ data: { ...incident, allowedTransitions: [] } })
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    expect(buttons('ステータス変更')).toHaveLength(0)
  })

  it('再オープンはコメントが必須で、コメントを送って履歴を取り直す', async () => {
    api.changeStatus.mockResolvedValue({ data: { ...incident, status: 'REOPENED', allowedTransitions: [] } })
    await mount(IncidentDetail, { incidentId: 1 })
    expect(text()).toContain('変更履歴はありません')
    await click('ステータス変更')
    expect(text()).toContain('コメント（任意）')
    await select().vm.$emit('update:modelValue', 'REOPENED')
    await flushPromises()
    expect(text()).toContain('コメント（必須）')
    expect(wrapper!.get('textarea').attributes('maxlength')).toBe('500')
    await wrapper!.get('textarea').setValue('  ')
    expect(buttons('変更')[0]!.attributes('disabled')).toBeDefined()
    await click('変更')
    expect(api.changeStatus).not.toHaveBeenCalled()

    api.getStatusHistories.mockResolvedValue({
      data: [
        { id: 1, fromStatus: null, toStatus: 'REPORTED', comment: null, user: { id: 1, displayName: '佐藤' }, createdAt: '2026-12-01T00:00:00' },
        { id: 2, fromStatus: 'RESOLVED', toStatus: 'REOPENED', comment: 'まだ直っていない', user: { id: 1, displayName: '佐藤' }, createdAt: '2026-12-02T00:00:00' },
      ],
    })
    await wrapper!.get('textarea').setValue('まだ直っていない')
    await click('変更')
    expect(api.changeStatus).toHaveBeenCalledWith(1, { status: 'REOPENED', comment: 'まだ直っていない' })
    const history = wrapper!.get('[data-testid="incident-status-history"]')
    expect(history.findAll('li')).toHaveLength(2)
    expect(history.text().replace(/\s+/g, ' ')).toMatch(/報告済み.*佐藤.*解決済み ?再オープン.*佐藤.*まだ直っていない/)
  })

  it('履歴の取り直しに失敗したら知らせて、再試行できる', async () => {
    api.changeStatus.mockResolvedValue({ data: incident })
    await mount(IncidentDetail, { incidentId: 1 })
    await click('ステータス変更')
    api.getStatusHistories.mockRejectedValueOnce(new Error('x'))
    await click('変更')
    expect(notice.error).toHaveBeenLastCalledWith('インシデントの取得に失敗しました')
    expect(text()).not.toContain('変更履歴はありません')
    await click('再試行')
    expect(text()).toContain('変更履歴はありません')
  })
})

describe('編集', () => {
  it('canEdit のときだけ編集ボタンが出て、edit を通知する', async () => {
    await mount(IncidentDetail, { incidentId: 1 })
    await click('編集')
    expect(wrapper!.emitted('edit')).toHaveLength(1)
    wrapper!.unmount()
    api.getIncident.mockResolvedValue({ data: { ...incident, canEdit: false } })
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    expect(buttons('編集')).toHaveLength(0)
  })

  it.each([
    ['organizations', OrganizationIncidentsPage],
    ['teams', TeamIncidentsPage],
  ])('%s のページで編集ダイアログが開き、保存後に詳細を取り直す', async (_kind, page) => {
    api.updateIncident.mockResolvedValue({ data: incident })
    await mount(page)
    await click('編集')
    expect(text()).toContain('インシデント編集')
    await wrapper!.get('textarea').setValue('')
    api.getIncident.mockResolvedValue({ data: { ...incident, title: '復旧した停電' } })
    await click('更新')
    expect(api.updateIncident).toHaveBeenCalledWith(1, { title: '停電', description: '', priority: 'HIGH' })
    expect(wrapper!.get('h2.text-xl').text()).toBe('復旧した停電')
  })

  it('編集対象を読み込めないときは保存できない', async () => {
    api.getIncident.mockRejectedValue(new Error('x'))
    await openDialog(IncidentForm, { editId: 1 })
    await wrapper!.get('input').setValue('上書き')
    expect(buttons('更新')[0]!.attributes('disabled')).toBeDefined()
  })
})

describe('カテゴリ', () => {
  it('無効カテゴリも取得して有効へ戻せ、空にした項目は空文字を送る', async () => {
    api.updateCategory.mockResolvedValue({ data: category })
    await openDialog(IncidentCategoryManager)
    expect(api.listCategories).toHaveBeenCalledWith('ORGANIZATION', 42, { includeInactive: true })
    await wrapper!.get('button .pi-pencil').trigger('click')
    await flushPromises()
    for (const value of ['建物', 'pi pi-home', '#3B82F6']) {
      const input = wrapper!.findAll('input').find((i) => i.element.value === value)
      await input!.setValue('')
    }
    await wrapper!.getComponent({ name: 'ToggleSwitch' }).vm.$emit('update:modelValue', true)
    await click('更新')
    expect(api.updateCategory).toHaveBeenCalledWith(5, {
      name: '設備', description: '', icon: '', color: '', slaHours: 24, isActive: true, sortOrder: 1,
    })
  })

  it('入力の上限を持ち、カラーの形式が不正なら理由を出して送れない', async () => {
    await openDialog(IncidentCategoryManager)
    await click('新規作成')
    await wrapper!.get('input[placeholder="カテゴリ名"]').setValue('電気')
    await wrapper!.get('input[placeholder="#3B82F6"]').setValue('red')
    expect(text()).toContain('カラーは #RRGGBB の形式で入力してください')
    expect(buttons('作成')[0]!.attributes('disabled')).toBeDefined()
    const limits = wrapper!.findAll('input[maxlength]').map((i) => i.attributes('maxlength'))
    expect(limits).toEqual(['100', '500', '30', '7'])
  })

  it('報告フォームでは有効なカテゴリだけを選べる', async () => {
    api.listCategories.mockResolvedValue({ data: [category, { ...category, id: 6, isActive: true }] })
    await openDialog(IncidentForm)
    expect(select().props('options')).toEqual([expect.objectContaining({ id: 6 })])
  })
})
