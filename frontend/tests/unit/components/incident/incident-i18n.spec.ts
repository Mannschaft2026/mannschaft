import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import IncidentCategoryManager from '~/components/incident/IncidentCategoryManager.vue'
import IncidentDetail from '~/components/incident/IncidentDetail.vue'
import IncidentForm from '~/components/incident/IncidentForm.vue'
import IncidentList from '~/components/incident/IncidentList.vue'
import TeamIncidentsPage from '~/pages/teams/[slug]/incidents.vue'

/**
 * インシデント画面のうち、実機では出しにくい文言（失敗の通知・SLA・コメント・編集）を確かめる（CMP-260905-2214）。
 * 画面の操作と6言語の表示は実機 spec（cmp-260905-2214-incidents-i18n.real.spec.ts）で確かめる。
 */
const { api, notice, getTeam, confirmAction } = vi.hoisted(() => {
  const names = [
    'listIncidents', 'getIncident', 'reportIncident', 'updateIncident', 'deleteIncident', 'changeStatus',
    'assignIncident', 'listAssigneeCandidates', 'getComments', 'getStatusHistories', 'listCategories', 'createCategory', 'updateCategory', 'deleteCategory',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    getTeam: vi.fn(),
    confirmAction: vi.fn(),
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  }
})
mockNuxtImport('useIncidentApi', () => () => api)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction, closeConfirm: vi.fn() }))
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId: async () => 42 }))

mockNuxtImport('useTeamApi', () => () => ({ getTeam }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: ref(true), isMember: ref(true), loadPermissions: async () => ({ ok: true }) }))
mockNuxtImport('useTeamAccessGate', () => () => ({
  state: ref('ok'), error: ref(null), load: vi.fn(), onOk: (run: () => unknown) => { onMounted(run) },
}))

const HOUR = 3_600_000
const incident = {
  id: 1, scopeType: 'ORGANIZATION', scopeId: '42', categoryId: null, title: '停電', description: null, status: 'REPORTED',
  priority: 'HIGH', slaDeadline: '2026-12-01T00:00:00', isSlaBreached: true, reportedBy: 1, workflowRequestId: null,
  createdAt: '2026-12-01T00:00:00', updatedAt: '2026-12-01T00:00:00', allowedTransitions: ['ACKNOWLEDGED'], canEdit: true, assignees: [],
}
const category = {
  id: 5, scopeType: 'ORGANIZATION', scopeId: '42', name: '設備', description: '建物', icon: null, color: null,
  slaHours: 24, isActive: false, sortOrder: 1,
}
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown>) {
  wrapper = await mountSuspended(component, { props, global: { stubs: { Dialog: Overlay } } })
  await flushPromises()
}
const scope = { scopeType: 'ORGANIZATION', scopeId: '42' }
/** ダイアログの部品は、閉じた状態から開いたときに読み込む。 */
async function openDialog(component: Component, props: Record<string, unknown> = {}) {
  await mount(component, { ...scope, ...props, visible: false })
  await wrapper!.setProps({ visible: true })
  await flushPromises()
}
async function click(label: string, last = false) {
  const found = wrapper!.findAll('button').filter((b) => b.text() === label)
  expect(found.length, label).toBeGreaterThan(0)
  await found.at(last ? -1 : 0)!.trigger('click')
  await flushPromises()
}
async function clickIcon(icon: string) {
  await wrapper!.get(`button .${icon}`).trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const failing = () => Promise.reject(new Error('x'))

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  api.getIncident.mockResolvedValue({ data: incident })
  api.getComments.mockResolvedValue({ data: [] })
  api.getStatusHistories.mockResolvedValue({ data: [] })
  api.listCategories.mockResolvedValue({ data: [category] })
  api.listAssigneeCandidates.mockResolvedValue({ data: [{ userId: 9, displayName: '佐藤' }] })
})
/** 直近の確認ダイアログを承諾する。 */
async function accept() {
  await confirmAction.mock.lastCall![0].onAccept()
  await flushPromises()
}
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('一覧', () => {
  it('状態・優先度・SLA・期限・件数を日本語で出し、表示言語の切替に追従する', async () => {
    const item = { id: 1, title: 'x', status: 'REPORTED', priority: 'LOW', slaDeadline: null, isSlaBreached: false, reportedBy: 1, createdAt: '2026-12-01T00:00:00' }
    api.listIncidents.mockResolvedValue({
      data: [
        { ...item, isSlaBreached: true, slaDeadline: '2026-12-01T00:00:00' },
        { ...item, id: 2, status: 'IN_PROGRESS', priority: 'MEDIUM', slaDeadline: new Date(Date.now() + HOUR).toISOString() },
        { ...item, id: 3, status: 'RESOLVED', priority: 'HIGH' },
        { ...item, id: 4, status: 'CLOSED', priority: 'CRITICAL' },
      ],
      meta: { page: 0, size: 20, total: 24, totalPages: 2 },
    })
    await mount(IncidentList, { ...scope, canManage: true })
    expect(text()).toMatch(/報告済み ?低 ?SLA超過.*期限: .*対応中 ?中 ?SLA間近.*解決済み ?高.*クローズ ?緊急/)
    expect(text()).toContain('1 / 2 (24件)')
    const { $i18n } = useNuxtApp()
    try {
      await $i18n.setLocale('en')
      await flushPromises()
      expect(text()).toMatch(/Reported ?Low ?SLA breached.*Due: .*In progress ?Medium ?SLA due soon.*Resolved ?High.*Closed ?Critical/)
      expect(wrapper!.getComponent({ name: 'Select' }).props('options')).toContainEqual({ label: 'In progress', value: 'IN_PROGRESS' })
    } finally {
      await $i18n.setLocale('ja')
    }
  // 言語の切替はロケール一式を読み込むため、混んだ CI では既定の5秒を超える
  }, 60_000)

  it('取得に失敗したら、再試行とダッシュボードへの戻り先を出す', async () => {
    api.listIncidents.mockImplementation(failing)
    await mount(IncidentList, scope)
    expect(text()).toContain('インシデント一覧を表示できませんでした')
    expect(text()).toContain('ダッシュボードへ戻る')
    api.listIncidents.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
    await click('再試行')
    expect(text()).toContain('インシデントがありません')
  })
})

describe('チームのページ', () => {
  it('チーム情報の取得に失敗したら知らせ、再試行で一覧を出す', async () => {
    getTeam.mockImplementationOnce(failing).mockResolvedValue({ data: { numericId: 42 } })
    api.listIncidents.mockResolvedValue({ data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } })
    await mount(TeamIncidentsPage, {})
    expect(text()).toContain('インシデント管理')
    expect(text()).toContain('チーム情報の取得に失敗しました。')
    await click('再試行')
    expect(text()).not.toContain('チーム情報の取得に失敗しました。')
    expect(text()).toContain('インシデントがありません')
  })
})

describe('詳細', () => {
  it('コメントと SLA を出し、状態変更・割当・削除の失敗を知らせる', async () => {
    api.getComments.mockResolvedValue({ data: [{ id: 1, incidentId: 1, userId: 7, user: { id: 7, displayName: '山田' }, isInternal: false, body: '確認中', createdAt: '2026-12-01T00:00:00' }] })
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    expect(text()).toMatch(/SLA超過.*報告日: .*更新日: .*期限: .*説明なし.*コメント 1件.*山田/)

    api.changeStatus.mockImplementation(failing)
    await click('ステータス変更')
    await click('変更')
    expect(notice.error).toHaveBeenLastCalledWith('ステータスの変更に失敗しました')
    await click('キャンセル')

    api.assignIncident.mockImplementation(failing)
    await click('担当者割当')
    await wrapper!.getComponent({ name: 'Select' }).vm.$emit('update:modelValue', 9)
    await click('割当')
    expect(notice.error).toHaveBeenLastCalledWith('担当者の割り当てに失敗しました')
    await click('キャンセル')

    api.deleteIncident.mockImplementation(failing)
    await click('削除')
    await accept()
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')
  })

  it.each([
    [403, '見つからないか閲覧権限がありません'],
    [500, 'インシデントの取得に失敗しました'],
  ])('取得が %i で失敗したときの文言', async (status, message) => {
    api.getIncident.mockRejectedValue({ status })
    await mount(IncidentDetail, { incidentId: 1 })
    expect(text()).toContain(message)
    expect(text()).toContain('一覧へ戻る')
    expect(notice.error).toHaveBeenLastCalledWith('インシデントの取得に失敗しました')
  })
})

describe('報告・編集', () => {
  it('報告の失敗を知らせる', async () => {
    api.reportIncident.mockImplementation(failing)
    await openDialog(IncidentForm)
    expect(text()).toContain('インシデント報告')
    await wrapper!.get('input[placeholder="インシデントのタイトル"]').setValue('停電')
    await click('報告')
    expect(notice.error).toHaveBeenLastCalledWith('報告に失敗しました')
  })

  it('編集の見出しと、成功・失敗・取得の失敗を日本語で出す', async () => {
    await openDialog(IncidentForm, { editId: 1 })
    expect(text()).toContain('インシデント編集')
    api.updateIncident.mockImplementationOnce(failing)
    await click('更新')
    expect(notice.error).toHaveBeenLastCalledWith('更新に失敗しました')
    api.updateIncident.mockResolvedValueOnce({ data: incident })
    await click('更新')
    expect(notice.success).toHaveBeenLastCalledWith('インシデントを更新しました')
    wrapper!.unmount()
    api.getIncident.mockImplementation(failing)
    await openDialog(IncidentForm, { editId: 1 })
    expect(notice.error).toHaveBeenLastCalledWith('インシデントの取得に失敗しました')
  })
})

describe('カテゴリ管理', () => {
  it('一覧の表示と、取得・作成・更新・削除の失敗を日本語で出す', async () => {
    api.listCategories.mockImplementationOnce(failing)
    await openDialog(IncidentCategoryManager)
    expect(notice.error).toHaveBeenLastCalledWith('カテゴリの取得に失敗しました')
    expect(text()).toContain('カテゴリがありません')
    wrapper!.unmount()

    await openDialog(IncidentCategoryManager)
    expect(text()).toMatch(/1件のカテゴリ.*設備 ?無効 ?SLA: 24時間 ?\/ 建物/)
    api.deleteCategory.mockImplementation(failing)
    await clickIcon('pi-trash')
    await accept()
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')
    api.updateCategory.mockImplementation(failing)
    await clickIcon('pi-pencil')
    expect(text()).toContain('有効')
    await click('更新')
    expect(notice.error).toHaveBeenLastCalledWith('更新に失敗しました')
    await click('一覧に戻る')
    api.createCategory.mockImplementation(failing)
    await click('新規作成')
    await wrapper!.get('input[placeholder="カテゴリ名"]').setValue('新規')
    await click('作成')
    expect(notice.error).toHaveBeenLastCalledWith('作成に失敗しました')
  })
})
