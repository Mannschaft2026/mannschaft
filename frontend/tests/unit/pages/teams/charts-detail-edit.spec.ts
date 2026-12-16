import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { computed, defineComponent, h, nextTick } from 'vue'
import type { VueWrapper } from '@vue/test-utils'
import Page from '~/pages/teams/[slug]/charts.vue'
import { useScopeNotFound } from '~/composables/useScopeNotFound'
import type { ChartRecordDetail, ChartRecordSummary } from '~/types/chart'
import type { MemberResponse } from '~/types/member'

/**
 * CMP-261204-1816 pages/teams/[slug]/charts.vue — 詳細・編集・ピン・写真・業務エラー。
 *   AC-3  sectionsEnabled が {}・{PHOTOS:true}・{PHOTOS:false} のどれでも詳細が開く。キーが無ければ表示、false のときだけ隠す
 *   AC-5  編集の導線があり、PUT に既存値を持ち回す。共有の変更は PATCH /share を別に呼ぶ（AC-5b）
 *   AC-6  ピンは現在値を反転して送る
 *   AC-12 来店日・次回推奨日は暦日として出す（西側TZでも前日にずれない）
 *   AC-13 編集・新規・写真追加は ADMIN/DEPUTY_ADMIN にだけ出す
 *   AC-14 業務エラー（ピン上限・写真上限・形式違反・404・409）を handleApiError でトーストに出す
 *   AC-15 匿名化カルテ（customerUserId=null）を例外なく表示する
 *   AC-18 保存後に詳細と version を取り直す
 *   CMP-261207-0105 フォームを開くたびに担当者候補 API を取り直してフォームへ渡す。失敗ならフォームを開かない
 */

const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  get: vi.fn(),
  create: vi.fn(),
  update: vi.fn(),
  togglePin: vi.fn(),
  uploadPhoto: vi.fn(),
  share: vi.fn(),
  listStaffCandidates: vi.fn(),
  getAllMembers: vi.fn(),
  getTeam: vi.fn(),
  notifySuccess: vi.fn(),
  notifyError: vi.fn(),
  handleApiError: vi.fn(),
  canManage: { value: true },
}))

mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' }, query: {}, path: '/teams/team-a/charts' }))
mockNuxtImport('useChartApi', () => () => ({
  list: mocks.list,
  get: mocks.get,
  create: mocks.create,
  update: mocks.update,
  togglePin: mocks.togglePin,
  uploadPhoto: mocks.uploadPhoto,
  share: mocks.share,
  listStaffCandidates: mocks.listStaffCandidates,
}))
mockNuxtImport('useTeamApi', () => () => ({ getAllMembers: mocks.getAllMembers, getTeam: mocks.getTeam }))
mockNuxtImport('useRoleAccess', () => () => ({
  // CMP-261205-2113: 管理者判定は roleName・permissions・isScopeAdmin から resolveChartManage で行う
  roleName: computed(() => (mocks.canManage.value ? 'ADMIN' : 'MEMBER')),
  permissions: computed(() => [] as string[]),
  isScopeAdmin: computed(() => mocks.canManage.value),
  roleResolved: computed(() => true),
  roleLoadFailed: computed(() => false),
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useNotification', () => () => ({ success: mocks.notifySuccess, error: mocks.notifyError, warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({
  handleApiError: mocks.handleApiError,
  handleError: mocks.handleApiError,
  resolveMessage: vi.fn(),
  getFieldErrors: vi.fn(() => ({})),
}))
// 西側TZの利用者。暦日（yyyy-MM-dd）を瞬間として扱うと前日に化けるため、暦日整形を検査できる
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 2, timezone: 'America/Los_Angeles' } }))

// PrimeVue の Dialog は body へテレポートするため、表示中だけ中身を描くスタブにする
const DialogStub = defineComponent({
  name: 'DialogStub',
  props: ['visible', 'header'],
  setup: (props, { slots }) => () =>
    props.visible ? h('div', { 'data-testid': 'dialog', 'data-header': props.header }, slots.default?.()) : null,
})

const SUMMARY: ChartRecordSummary = {
  id: 7,
  teamId: 5,
  customerUserId: 10,
  customerDisplayName: '佐藤花子',
  staffUserId: 3,
  staffDisplayName: '副管理者',
  visitDate: '2026-08-20',
  isPinned: true,
}

function detail(overrides: Partial<ChartRecordDetail> = {}): ChartRecordDetail {
  return {
    id: 7,
    teamId: 5,
    customerUserId: 10,
    customerDisplayName: '佐藤花子',
    staffUserId: 3,
    staffDisplayName: '副管理者',
    visitDate: '2026-08-20',
    chiefComplaint: '肩こり',
    treatmentNote: '施術メモ本文',
    nextRecommendation: '2週間後に再来',
    nextVisitRecommendedDate: '2026-09-03',
    allergyInfo: '金属アレルギー',
    isSharedToCustomer: false,
    isPinned: true,
    sectionsEnabled: {},
    photos: [{ id: 1, photoType: 'BEFORE', signedUrl: 'https://cdn.example.test/b.png' }],
    version: 4,
    ...overrides,
  }
}

const MEMBERS: MemberResponse[] = [
  { userId: 10, displayName: '佐藤花子', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01T00:00:00Z' },
  { userId: 3, displayName: '副管理者', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-01T00:00:00Z' },
]
const STAFF_CANDIDATES = [
  { userId: 2, displayName: '山田スタッフ' },
  { userId: 3, displayName: '副管理者' },
]

async function flush() {
  for (let i = 0; i < 8; i++) await Promise.resolve()
  await nextTick()
}

async function mountPage() {
  const wrapper = await mountSuspended(Page, { global: { stubs: { Dialog: DialogStub } } })
  await flush()
  return wrapper
}

async function openDetail(wrapper: VueWrapper, chart: ChartRecordSummary = SUMMARY) {
  wrapper.findComponent({ name: 'ChartList' }).vm.$emit('select', chart)
  await flush()
}

function detailDialog(wrapper: VueWrapper) {
  return wrapper.get('[data-testid="chart-detail"]')
}

const businessError = (status: number, code: string, message: string) => ({
  statusCode: status,
  response: { status },
  data: { error: { code, message } },
})

beforeEach(() => {
  useScopeNotFound().reset()
  for (const fn of [mocks.list, mocks.get, mocks.create, mocks.update, mocks.togglePin, mocks.uploadPhoto, mocks.share,
    mocks.getAllMembers, mocks.getTeam, mocks.notifySuccess, mocks.notifyError, mocks.handleApiError,
    mocks.listStaffCandidates]) fn.mockReset()
  mocks.listStaffCandidates.mockResolvedValue({ data: STAFF_CANDIDATES })
  mocks.canManage.value = true
  mocks.list.mockResolvedValue({ data: [SUMMARY], meta: { total: 1, page: 0, size: 20, totalPages: 1 } })
  mocks.get.mockResolvedValue({ data: detail() })
  mocks.getAllMembers.mockResolvedValue({ data: MEMBERS })
  // ゲート（useTeamAccessGate）の可否判定。200 で ok にして本文の読み込みへ進める
  mocks.getTeam.mockResolvedValue({ data: { id: 5, slug: 'team-a' } })
  mocks.update.mockResolvedValue({ data: detail({ version: 5 }) })
  mocks.share.mockResolvedValue({ data: { id: 7, isSharedToCustomer: true } })
  mocks.togglePin.mockResolvedValue({ data: { id: 7, isPinned: false } })
  mocks.create.mockResolvedValue({ data: detail({ id: 8 }) })
  mocks.uploadPhoto.mockResolvedValue({ data: { id: 9 } })
})

beforeEach(async () => {
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('詳細（AC-3・AC-12・AC-15）', () => {
  it.each<{ label: string; sectionsEnabled: Record<string, boolean>; photosShown: boolean }>([
    { label: '{}（キーなし＝有効）', sectionsEnabled: {}, photosShown: true },
    { label: '{PHOTOS:true}', sectionsEnabled: { PHOTOS: true }, photosShown: true },
    { label: '{PHOTOS:false}', sectionsEnabled: { PHOTOS: false }, photosShown: false },
  ])('sectionsEnabled=$label でも例外なく開き、写真欄の表示は $photosShown', async ({ sectionsEnabled, photosShown }) => {
    mocks.get.mockResolvedValue({ data: detail({ sectionsEnabled }) })
    const wrapper = await mountPage()
    await openDetail(wrapper)
    expect(mocks.get).toHaveBeenCalledWith('team-a', 7)
    const text = detailDialog(wrapper).text()
    expect(text).toContain('佐藤花子')
    expect(text).toContain('副管理者')
    expect(text).toContain('肩こり')
    expect(text).toContain('施術メモ本文')
    expect(text).toContain('2週間後に再来')
    expect(text).toContain('金属アレルギー')
    expect(wrapper.find('[data-testid="chart-photos"]').exists()).toBe(photosShown)
  })

  it('ALLERGY が明示的に false のときだけアレルギー欄を隠す', async () => {
    mocks.get.mockResolvedValue({ data: detail({ sectionsEnabled: { ALLERGY: false } }) })
    const wrapper = await mountPage()
    await openDetail(wrapper)
    expect(detailDialog(wrapper).text()).not.toContain('金属アレルギー')
    expect(wrapper.find('[data-testid="chart-photos"]').exists()).toBe(true)
  })

  it('AC-12: 来店日・次回推奨日は暦日として出す（西側TZでも前日にならない）', async () => {
    const wrapper = await mountPage()
    await openDetail(wrapper)
    const text = detailDialog(wrapper).text()
    expect(text).toContain('8月20日（木）')
    expect(text).toContain('9月3日（木）')
    expect(text).not.toContain('8月19日')
  })

  it('AC-15: 匿名化カルテ（customerUserId・顧客名なし、担当名なし）も例外なく開き、代わりの表記を出す', async () => {
    mocks.get.mockResolvedValue({
      data: detail({ customerUserId: undefined, customerDisplayName: undefined, staffDisplayName: undefined, photos: undefined, sectionsEnabled: undefined }),
    })
    const wrapper = await mountPage()
    await openDetail(wrapper, { ...SUMMARY, customerUserId: undefined, customerDisplayName: undefined })
    const text = detailDialog(wrapper).text()
    expect(text).toContain('顧客情報なし')
    expect(text).toContain('担当者未設定')
  })

  it('AC-14: 詳細の 404 は業務エラーとして handleApiError に渡す', async () => {
    const err = businessError(404, 'CHART_001', 'カルテが見つかりません')
    mocks.get.mockRejectedValue(err)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
    expect(wrapper.find('[data-testid="chart-detail"]').exists()).toBe(false)
  })
})

describe('編集（AC-5・AC-5b・AC-18）', () => {
  it('詳細の「編集」から編集フォームを開き、既存のカルテを渡す', async () => {
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    expect(mocks.getAllMembers).toHaveBeenCalledWith('team-a')
    const form = wrapper.findComponent({ name: 'ChartForm' })
    expect(form.exists()).toBe(true)
    expect(form.props('chart')).toMatchObject({ id: 7, version: 4 })
    expect(form.props('members')).toEqual(MEMBERS)
    expect(mocks.listStaffCandidates).toHaveBeenCalledWith('team-a')
    expect(form.props('staffCandidates')).toEqual(STAFF_CANDIDATES)
  })

  it('CMP-261207-0105: フォームを開くたびに担当者候補を取り直す', async () => {
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    expect(mocks.listStaffCandidates).toHaveBeenCalledTimes(1)
    const changed = [{ userId: 3, displayName: '副管理者' }]
    mocks.listStaffCandidates.mockResolvedValue({ data: changed })
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    expect(mocks.listStaffCandidates).toHaveBeenCalledTimes(2)
    expect(wrapper.findComponent({ name: 'ChartForm' }).props('staffCandidates')).toEqual(changed)
  })

  it('CMP-261207-0105: 遅れて届いた先の起動要求の応答は捨て、後の起動で開いたフォームの入力を消さない', async () => {
    let resolveFirst!: (value: { data: typeof STAFF_CANDIDATES }) => void
    mocks.listStaffCandidates.mockImplementationOnce(() => new Promise((resolve) => { resolveFirst = resolve }))
    const wrapper = await mountPage()
    await openDetail(wrapper)
    const edit = wrapper.get('[data-testid="chart-detail-edit"]')
    // 1 回目（応答が遅い）→ 2 回目（すぐ応答）の順に起動する
    await edit.trigger('click')
    await edit.trigger('click')
    await flush()
    expect(mocks.listStaffCandidates).toHaveBeenCalledTimes(2)
    const form = wrapper.findComponent({ name: 'ChartForm' })
    expect(form.exists()).toBe(true)
    await wrapper.get('[data-testid="chart-form-treatment-note"]').setValue('入力中のメモ')
    const formKeyBefore = form.vm.$.vnode.key

    // 遅れて 1 回目の応答が届いても、フォームを作り直さない・候補を古い結果で上書きしない
    resolveFirst({ data: [{ userId: 99, displayName: '古い候補' }] as unknown as typeof STAFF_CANDIDATES })
    await flush()
    await flush()
    const after = wrapper.findComponent({ name: 'ChartForm' })
    expect(after.vm.$.vnode.key).toBe(formKeyBefore)
    expect((wrapper.get('[data-testid="chart-form-treatment-note"]').element as HTMLTextAreaElement).value)
      .toBe('入力中のメモ')
    expect(after.props('staffCandidates')).toEqual(STAFF_CANDIDATES)
  })

  it('CMP-261207-0105: 遅れて届いた先の起動要求の失敗は通知しない（最新の起動だけを反映する）', async () => {
    let rejectFirst!: (e: unknown) => void
    mocks.listStaffCandidates.mockImplementationOnce(() => new Promise((_, reject) => { rejectFirst = reject }))
    const wrapper = await mountPage()
    await openDetail(wrapper)
    const edit = wrapper.get('[data-testid="chart-detail-edit"]')
    await edit.trigger('click')
    await edit.trigger('click')
    await flush()
    rejectFirst(businessError(500, 'COMMON_999', 'late'))
    await flush()
    expect(mocks.handleApiError).not.toHaveBeenCalled()
    expect(wrapper.findComponent({ name: 'ChartForm' }).exists()).toBe(true)
  })

  it('CMP-261207-0105: 担当者候補の取得に失敗したら handleApiError に渡し、フォームを開かない', async () => {
    const err = businessError(403, 'COMMON_002', 'forbidden')
    mocks.listStaffCandidates.mockRejectedValue(err)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
    expect(wrapper.findComponent({ name: 'ChartForm' }).exists()).toBe(false)
  })

  it('保存すると PUT し、共有が変わったときだけ PATCH /share を呼び、詳細と version を取り直す', async () => {
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    const body = { version: 4, visitDate: '2026-08-20', staffUserId: 3, treatmentNote: '更新' }
    mocks.get.mockResolvedValue({ data: detail({ version: 6, treatmentNote: '更新', isSharedToCustomer: true }) })
    wrapper.findComponent({ name: 'ChartForm' }).vm.$emit('update', body, true)
    await flush()
    expect(mocks.update).toHaveBeenCalledWith('team-a', 7, body)
    expect(mocks.share).toHaveBeenCalledWith('team-a', 7, true)
    expect(mocks.get).toHaveBeenCalledTimes(2)
    expect(mocks.notifySuccess).toHaveBeenCalled()
    // AC-18: 取り直した詳細（version 6）が表示され、次の編集に渡る
    expect(detailDialog(wrapper).text()).toContain('更新')
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    expect(wrapper.findComponent({ name: 'ChartForm' }).props('chart')).toMatchObject({ version: 6 })
  })

  it('PUT は成功・PATCH /share は失敗: フォームを閉じ、詳細・一覧と version を取り直してからエラーを出す', async () => {
    const shareErr = businessError(400, 'COMMON_001', 'share failed')
    mocks.share.mockRejectedValue(shareErr)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    const listCallsBefore = mocks.list.mock.calls.length
    mocks.get.mockResolvedValue({ data: detail({ version: 6, treatmentNote: '更新後' }) })
    wrapper.findComponent({ name: 'ChartForm' }).vm.$emit('update', { version: 4, visitDate: '2026-08-20' }, true)
    await flush()
    expect(mocks.update).toHaveBeenCalled()
    expect(mocks.share).toHaveBeenCalledWith('team-a', 7, true)
    // 更新は反映済みなので、フォームは閉じて詳細へ戻る（失敗に見せない）
    expect(wrapper.findComponent({ name: 'ChartForm' }).exists()).toBe(false)
    expect(mocks.get).toHaveBeenCalledTimes(2)
    expect(mocks.list.mock.calls.length).toBeGreaterThan(listCallsBefore)
    expect(detailDialog(wrapper).text()).toContain('更新後')
    // share の失敗は握りつぶさず通知する
    expect(mocks.handleApiError).toHaveBeenCalledWith(shareErr)
    // 次の編集は取り直した version を使う
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    expect(wrapper.findComponent({ name: 'ChartForm' }).props('chart')).toMatchObject({ version: 6 })
  })

  it('共有が変わらなければ PATCH /share を呼ばない', async () => {
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    wrapper.findComponent({ name: 'ChartForm' }).vm.$emit('update', { version: 4, visitDate: '2026-08-20' }, false)
    await flush()
    expect(mocks.update).toHaveBeenCalled()
    expect(mocks.share).not.toHaveBeenCalled()
  })

  it('AC-14: 更新の 409 は業務エラーとして handleApiError に渡す', async () => {
    const err = businessError(409, 'CHART_020', '他のユーザーによって更新されています。再読み込みしてください')
    mocks.update.mockRejectedValue(err)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    wrapper.findComponent({ name: 'ChartForm' }).vm.$emit('update', { version: 4, visitDate: '2026-08-20' }, false)
    await flush()
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
  })
})

describe('作成（AC-4）', () => {
  it('新規作成の本文をそのまま POST する', async () => {
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'ChartList' }).vm.$emit('create')
    await flush()
    expect(mocks.getAllMembers).toHaveBeenCalledWith('team-a')
    const form = wrapper.findComponent({ name: 'ChartForm' })
    expect(form.props('chart')).toBeUndefined()
    expect(form.props('defaultStaffUserId')).toBe(2)
    const body = { customerUserId: 10, visitDate: '2026-08-20', staffUserId: 2 }
    form.vm.$emit('create', body)
    await flush()
    expect(mocks.create).toHaveBeenCalledWith('team-a', body)
    expect(mocks.notifySuccess).toHaveBeenCalled()
  })
})

describe('ピン・写真（AC-6・AC-7・AC-14）', () => {
  it('AC-6: ピンは現在値を反転して送る', async () => {
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'ChartList' }).vm.$emit('pin', { ...SUMMARY, isPinned: true })
    await flush()
    expect(mocks.togglePin).toHaveBeenCalledWith('team-a', 7, false)
    wrapper.findComponent({ name: 'ChartList' }).vm.$emit('pin', { ...SUMMARY, isPinned: false })
    await flush()
    expect(mocks.togglePin).toHaveBeenLastCalledWith('team-a', 7, true)
  })

  it('AC-14: ピン上限（PIN_LIMIT_EXCEEDED）は業務エラーとして handleApiError に渡す', async () => {
    const err = businessError(400, 'CHART_016', 'ピン留めの上限（5件）を超えています')
    mocks.togglePin.mockRejectedValue(err)
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'ChartList' }).vm.$emit('pin', { ...SUMMARY, isPinned: false })
    await flush()
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
  })

  it.each([
    ['PHOTO_LIMIT_EXCEEDED', 'CHART_009'],
    ['INVALID_FILE_TYPE', 'CHART_017'],
  ])('AC-14: 写真の %s は業務エラーとして handleApiError に渡す', async (_name, code) => {
    const err = businessError(400, code, 'x')
    mocks.uploadPhoto.mockRejectedValue(err)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    const file = new File(['x'], 'a.png', { type: 'image/png' })
    wrapper.findComponent({ name: 'BeforeAfterPhoto' }).vm.$emit('upload', file, 'BEFORE')
    await flush()
    expect(mocks.uploadPhoto).toHaveBeenCalledWith('team-a', 7, file, 'BEFORE')
    expect(mocks.handleApiError).toHaveBeenCalledWith(err)
  })
})

/** 外から解決できる保留中の Promise（送信中の状態を作る） */
function deferred<T>() {
  let resolve!: (v: T) => void
  const promise = new Promise<T>((r) => { resolve = r })
  return { promise, resolve }
}

describe('連打による二重送信の防止（ALIC-1）', () => {
  it('作成: 送信中に再度押しても POST は 1 回だけで、送信中はボタンを無効にする', async () => {
    const pending = deferred<{ data: ChartRecordDetail }>()
    mocks.create.mockReturnValue(pending.promise)
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'ChartList' }).vm.$emit('create')
    await flush()
    const form = wrapper.findComponent({ name: 'ChartForm' })
    const body = { customerUserId: 10, visitDate: '2026-08-20' }
    form.vm.$emit('create', body)
    form.vm.$emit('create', body)
    form.vm.$emit('create', body)
    await flush()
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="chart-form-submit"]').attributes('disabled')).toBeDefined()
    pending.resolve({ data: detail({ id: 8 }) })
    await flush()
    expect(mocks.create).toHaveBeenCalledTimes(1)
  })

  it('作成: 失敗しても送信中を解除し、再送できる', async () => {
    mocks.create.mockRejectedValueOnce(businessError(400, 'COMMON_001', 'x'))
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'ChartList' }).vm.$emit('create')
    await flush()
    const body = { customerUserId: 10, visitDate: '2026-08-20' }
    wrapper.findComponent({ name: 'ChartForm' }).vm.$emit('create', body)
    await flush()
    wrapper.findComponent({ name: 'ChartForm' }).vm.$emit('create', body)
    await flush()
    expect(mocks.create).toHaveBeenCalledTimes(2)
  })

  it('更新: 送信中に再度押しても PUT・PATCH /share は 1 回だけで、送信中はボタンを無効にする', async () => {
    const pending = deferred<{ data: ChartRecordDetail }>()
    mocks.update.mockReturnValue(pending.promise)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    await wrapper.get('[data-testid="chart-detail-edit"]').trigger('click')
    await flush()
    const form = wrapper.findComponent({ name: 'ChartForm' })
    const body = { version: 4, visitDate: '2026-08-20' }
    form.vm.$emit('update', body, true)
    form.vm.$emit('update', body, true)
    form.vm.$emit('update', body, true)
    await flush()
    expect(mocks.update).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="chart-form-submit"]').attributes('disabled')).toBeDefined()
    pending.resolve({ data: detail({ version: 5 }) })
    await flush()
    expect(mocks.update).toHaveBeenCalledTimes(1)
    expect(mocks.share).toHaveBeenCalledTimes(1)
  })

  it('ピン: 送信中に再度押しても PATCH は 1 回だけで、送信中はピンを押せない', async () => {
    const pending = deferred<{ data: { id: number; isPinned: boolean } }>()
    mocks.togglePin.mockReturnValue(pending.promise)
    const wrapper = await mountPage()
    const list = wrapper.findComponent({ name: 'ChartList' })
    list.vm.$emit('pin', { ...SUMMARY, isPinned: true })
    list.vm.$emit('pin', { ...SUMMARY, isPinned: true })
    list.vm.$emit('pin', { ...SUMMARY, isPinned: true })
    await flush()
    expect(mocks.togglePin).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="chart-pin-7"]').attributes('disabled')).toBeDefined()
    pending.resolve({ data: { id: 7, isPinned: false } })
    await flush()
    expect(wrapper.get('[data-testid="chart-pin-7"]').attributes('disabled')).toBeUndefined()
  })

  it('写真: アップロード中に再度選んでも POST は 1 回だけ', async () => {
    const pending = deferred<{ data: { id: number } }>()
    mocks.uploadPhoto.mockReturnValue(pending.promise)
    const wrapper = await mountPage()
    await openDetail(wrapper)
    const file = new File(['x'], 'a.png', { type: 'image/png' })
    const photo = wrapper.findComponent({ name: 'BeforeAfterPhoto' })
    photo.vm.$emit('upload', file, 'BEFORE')
    photo.vm.$emit('upload', file, 'BEFORE')
    await flush()
    expect(mocks.uploadPhoto).toHaveBeenCalledTimes(1)
    expect(wrapper.findComponent({ name: 'BeforeAfterPhoto' }).props('uploading')).toBe(true)
    pending.resolve({ data: { id: 9 } })
    await flush()
    expect(wrapper.findComponent({ name: 'BeforeAfterPhoto' }).props('uploading')).toBe(false)
  })
})

describe('権限による出し分け（AC-13）', () => {
  it('管理者でなければ一覧・詳細・作成を出さず「権限がありません」にする（CMP-261205-2113 AC-16）', async () => {
    mocks.canManage.value = false
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="chart-forbidden"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="chart-detail"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(false)
  })

  it('管理者には編集ボタンと写真追加を出す', async () => {
    const wrapper = await mountPage()
    await openDetail(wrapper)
    expect(wrapper.find('[data-testid="chart-detail-edit"]').exists()).toBe(true)
    expect(wrapper.findComponent({ name: 'BeforeAfterPhoto' }).props('canUpload')).toBe(true)
    expect(wrapper.find('[data-testid="chart-list-create"]').exists()).toBe(true)
  })
})
