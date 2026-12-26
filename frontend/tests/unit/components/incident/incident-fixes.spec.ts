import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import { PageRouteSymbol } from '#app/components/injections'
import IncidentCategoryManager from '~/components/incident/IncidentCategoryManager.vue'
import IncidentDetail from '~/components/incident/IncidentDetail.vue'
import IncidentForm from '~/components/incident/IncidentForm.vue'
import IncidentList from '~/components/incident/IncidentList.vue'
import OrganizationIncidentsPage from '~/pages/organizations/[slug]/incidents.vue'
import TeamIncidentsPage from '~/pages/teams/[slug]/incidents.vue'

/** インシデントの既存不備の修正（CMP-261225-2346）。実 BE を通す確認は実機 spec で行う。 */
const { api, notice, confirmAction, closeConfirm, role } = vi.hoisted(() => {
  const names = [
    'listIncidents', 'getIncident', 'reportIncident', 'updateIncident', 'deleteIncident', 'changeStatus',
    'assignIncident', 'listAssigneeCandidates', 'getComments', 'getStatusHistories', 'listCategories',
    'createCategory', 'updateCategory', 'deleteCategory',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
    confirmAction: vi.fn(),
    closeConfirm: vi.fn(),
    role: { isAdminOrDeputy: false, isMember: false },
  }
})
mockNuxtImport('useIncidentApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction, closeConfirm }))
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

const messages = (lang: string) =>
  JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales', lang, 'incident.json'), 'utf-8')).incident as Record<string, Record<string, string>>
const STATUSES = ['REPORTED', 'ACKNOWLEDGED', 'IN_PROGRESS', 'RESOLVED', 'CONFIRMED', 'REOPENED', 'CLOSED']
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const incident = {
  id: 1, scopeType: 'TEAM', scopeId: '42', categoryId: null, title: '停電', description: null, status: 'REPORTED',
  priority: 'HIGH', slaDeadline: null, isSlaBreached: false, reportedBy: 1, workflowRequestId: null,
  createdAt: '2026-12-01T00:00:00', updatedAt: '2026-12-01T00:00:00',
  allowedTransitions: ['ACKNOWLEDGED', 'CLOSED'], canEdit: true, assignees: [],
}
const emptyPage = { data: [], meta: { page: 0, size: 20, total: 0, totalPages: 0 } }
const candidates = [{ userId: 9, displayName: '佐藤' }, { userId: 10, displayName: '鈴木' }]
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown> = {}, provide: Record<symbol, unknown> = {}) {
  wrapper = await mountSuspended(component, { props, global: { stubs: { Dialog: Overlay }, provide } })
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
  api.getStatusHistories.mockResolvedValue({ data: [] })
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
  it('絞り込みと変更（BE が全部を許したとき）の選択肢は7状態（OPEN なし）で、6言語の訳が出る', async () => {
    api.getIncident.mockResolvedValue({ data: { ...incident, allowedTransitions: STATUSES } })
    const { $i18n } = useNuxtApp()
    try {
      for (const lang of LANGS) {
        await $i18n.setLocale(lang)
        const page = messages(lang).page!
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

/** 応答の順番を試験から決められる約束。 */
function deferred() {
  let resolve!: (value?: unknown) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

describe('絞り込みを素早く切り替えたとき', () => {
  const pageOf = (title: string) => ({
    data: [{ ...incident, title }], meta: { page: 0, size: 20, total: 1, totalPages: 1 },
  })
  async function chooseTwice() {
    await mount(IncidentList, scope)
    const older = deferred()
    const newer = deferred()
    api.listIncidents.mockReturnValueOnce(older.promise).mockReturnValueOnce(newer.promise)
    await choose('REPORTED')
    await choose('CLOSED')
    return { older, newer }
  }

  it.each(['成功', '失敗'])('先の要求が後から%sしても、最後に選んだ状態の一覧を保つ', async (outcome) => {
    const { older, newer } = await chooseTwice()
    newer.resolve(pageOf('最後の選択'))
    await flushPromises()
    if (outcome === '成功') older.resolve(pageOf('先の選択'))
    else older.reject(new Error('x'))
    await flushPromises()
    expect(text()).toContain('最後の選択')
    expect(text()).not.toContain('先の選択')
    expect(text()).not.toContain('インシデント一覧を表示できませんでした')
  })

  it('先の要求が先に終わっても、最後の要求が終わるまで読み込み中のまま', async () => {
    const { older, newer } = await chooseTwice()
    older.resolve(pageOf('先の選択'))
    await flushPromises()
    expect(wrapper!.findComponent({ name: 'LoadingBounce' }).exists()).toBe(true)
    expect(text()).not.toContain('先の選択')
    newer.resolve(pageOf('最後の選択'))
    await flushPromises()
    expect(wrapper!.findComponent({ name: 'LoadingBounce' }).exists()).toBe(false)
    expect(text()).toContain('最後の選択')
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

describe('名前を引けない担当者（displayName が null）', () => {
  it('詳細では6言語の訳で出す', async () => {
    api.getIncident.mockResolvedValue({ data: { ...incident, assignees: [{ userId: 9, displayName: null }] } })
    const { $i18n } = useNuxtApp()
    try {
      for (const lang of LANGS) {
        await $i18n.setLocale(lang)
        const unknown = messages(lang).detail!.unknown_user
        expect(unknown, lang).toBeTruthy()
        await mount(IncidentDetail, { incidentId: 1 })
        expect(wrapper!.get('[data-testid="incident-assignees"]').text(), lang).toContain(unknown)
        wrapper!.unmount()
      }
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)

  it('候補では空欄にせず「不明なユーザー」で選べる', async () => {
    api.listAssigneeCandidates.mockResolvedValue({ data: [{ userId: 9, displayName: null }] })
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    await click('担当者割当')
    expect(select().props('options')).toEqual([{ userId: 9, displayName: '不明なユーザー' }])
  })
})

describe('報告中にカテゴリが使えなくなったとき', () => {
  const category = (id: number, name: string) => ({ id, name, isActive: true })
  const categorySelect = () => wrapper!.findAllComponents({ name: 'Select' })[0]!

  /** フォームを開き、件名・本文・カテゴリ（設備）を入れる。 */
  async function fillForm() {
    api.listCategories.mockResolvedValueOnce({ data: [category(5, '設備'), category(6, '騒音')] })
    await mount(IncidentForm, { ...scope, visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.get('input').setValue('停電')
    await wrapper!.get('textarea').setValue('3階が停電')
    categorySelect().vm.$emit('update:modelValue', 5)
    await flushPromises()
  }

  it('その旨を6言語で知らせ、選択だけを外して候補を取り直し、件名と本文は残してそのまま報告し直せる', async () => {
    const { $i18n } = useNuxtApp()
    try {
      for (const lang of LANGS) {
        await $i18n.setLocale(lang)
        const message = messages(lang).form!.category_unavailable
        expect(message, lang).toBeTruthy()
        api.reportIncident.mockReset()
        api.reportIncident.mockRejectedValueOnce(apiError(404, 'INCIDENT_001')).mockResolvedValueOnce({ data: incident })
        await fillForm()
        api.listCategories.mockResolvedValueOnce({ data: [category(6, '騒音')] })
        await click(messages(lang).list!.report!)

        expect(notice.error).toHaveBeenLastCalledWith(message)
        expect(categorySelect().props('modelValue')).toBeUndefined()
        expect(categorySelect().props('options')).toEqual([category(6, '騒音')])
        expect((wrapper!.get('input').element as HTMLInputElement).value).toBe('停電')
        expect((wrapper!.get('textarea').element as HTMLTextAreaElement).value).toBe('3階が停電')

        await click(messages(lang).list!.report!)
        expect(api.reportIncident).toHaveBeenLastCalledWith(
          expect.objectContaining({ title: '停電', description: '3階が停電', categoryId: undefined }),
        )
        expect(wrapper!.emitted('saved')).toHaveLength(1)
        wrapper!.unmount()
      }
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)

  it('候補の取り直しに失敗しても、使えないカテゴリは候補に残さない', async () => {
    api.reportIncident.mockRejectedValue(apiError(404, 'INCIDENT_001'))
    await fillForm()
    api.listCategories.mockRejectedValueOnce(new Error('x'))
    await click('報告')
    expect(categorySelect().props('options')).toEqual([category(6, '騒音')])
  })

  it('ほかの失敗では、選んだカテゴリを外さない', async () => {
    api.reportIncident.mockRejectedValue(apiError(500, 'COMMON_999'))
    await fillForm()
    await click('報告')
    expect(notice.error).toHaveBeenLastCalledWith('報告に失敗しました')
    expect(categorySelect().props('modelValue')).toBe(5)
    expect(api.listCategories).toHaveBeenCalledTimes(1)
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

describe('削除の確認を出したまま画面を離れたとき', () => {
  async function openCategoryConfirm() {
    api.listCategories.mockResolvedValue({ data: [{ id: 5, name: '設備', isActive: true }] })
    await mount(IncidentCategoryManager, { ...scope, visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.get('button .pi-trash').trigger('click')
    expect(closeConfirm).not.toHaveBeenCalled()
  }

  it('インシデントの詳細が消えたら、確認を閉じる', async () => {
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    await click('削除')
    expect(closeConfirm).not.toHaveBeenCalled()
    wrapper!.unmount()
    expect(closeConfirm).toHaveBeenCalledTimes(1)
  })

  it('別のインシデントに切り替わったら、確認を閉じる', async () => {
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    await click('削除')
    await wrapper!.setProps({ incidentId: 2 })
    expect(closeConfirm).toHaveBeenCalledTimes(1)
  })

  it('カテゴリ管理が消えたら、確認を閉じる', async () => {
    await openCategoryConfirm()
    wrapper!.unmount()
    expect(closeConfirm).toHaveBeenCalledTimes(1)
  })

  it('カテゴリ管理のダイアログを閉じたら、確認を閉じる', async () => {
    await openCategoryConfirm()
    await wrapper!.setProps({ visible: false })
    expect(closeConfirm).toHaveBeenCalledTimes(1)
  })
})

describe('削除を承諾し、処理中に画面を離れたとき', () => {
  async function acceptDelete() {
    const response = deferred()
    api.deleteIncident.mockReturnValueOnce(response.promise)
    await mount(IncidentDetail, { incidentId: 1, canManage: true })
    await click('削除')
    const done = confirmAction.mock.lastCall![0].onAccept() as Promise<void>
    return { response, done }
  }

  it('そのまま待てば、件名を付けずに知らせて一覧へ戻る', async () => {
    const { response, done } = await acceptDelete()
    response.resolve()
    await done
    expect(notice.success).toHaveBeenLastCalledWith('インシデントを削除しました')
    expect(wrapper!.emitted('back')).toHaveLength(1)
  })

  it.each(['成功', '失敗'])('別のインシデントを開いていたら、%sを元の件名付きで知らせ、一覧へは戻さない', async (outcome) => {
    const { response, done } = await acceptDelete()
    api.getIncident.mockResolvedValue({ data: { ...incident, id: 2, title: '漏水' } })
    await wrapper!.setProps({ incidentId: 2 })
    await flushPromises()
    if (outcome === '成功') response.resolve()
    else response.reject(new Error('x'))
    await done
    if (outcome === '成功') expect(notice.success).toHaveBeenLastCalledWith('インシデントを削除しました', '停電')
    else expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました', '停電')
    expect(wrapper!.emitted('back')).toBeUndefined()
    expect(text()).toContain('漏水')
  })

  it('詳細が消えた後の結果は、件名付きで知らせる', async () => {
    const { response, done } = await acceptDelete()
    wrapper!.unmount()
    response.resolve()
    await done
    expect(notice.success).toHaveBeenLastCalledWith('インシデントを削除しました', '停電')
  })

  it.each([
    ['チーム', TeamIncidentsPage, 'teams'],
    ['組織', OrganizationIncidentsPage, 'organizations'],
  ])('%sのページ: 次のページへ移った後に「戻る」が届いても、一覧へ引き戻さない', async (_, page, kind) => {
    const router = useRouter()
    await router.push('/')
    // 次のページの準備中は、まだ表示中の古いページが元の route を持ち続ける
    const route = { path: `/${kind}/x/incidents`, params: { slug: 'x' }, query: { incidentId: '1' } }
    await mount(page, {}, { [PageRouteSymbol]: route })
    const replace = vi.spyOn(router, 'replace').mockResolvedValue(undefined)
    try {
      wrapper!.getComponent(IncidentDetail).vm.$emit('back')
      await flushPromises()
      expect(replace).not.toHaveBeenCalled()
    } finally {
      replace.mockRestore()
    }
  })

  it('カテゴリ管理を閉じた後は、削除の結果だけを知らせ、カテゴリを読み直さない', async () => {
    const response = deferred()
    api.deleteCategory.mockReturnValueOnce(response.promise)
    api.listCategories.mockResolvedValue({ data: [{ id: 5, name: '設備', isActive: true }] })
    await mount(IncidentCategoryManager, { ...scope, visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await wrapper!.get('button .pi-trash').trigger('click')
    const done = confirmAction.mock.lastCall![0].onAccept() as Promise<void>
    await wrapper!.setProps({ visible: false })
    response.resolve()
    await done
    expect(notice.success).toHaveBeenCalledWith('カテゴリを削除しました')
    expect(api.listCategories).toHaveBeenCalledTimes(1)
  })
})
