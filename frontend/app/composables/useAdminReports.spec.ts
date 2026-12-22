// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent } from 'vue'
import { mount } from '@vue/test-utils'
import { parseStatusQuery, useAdminReports as useAdminReportsRaw } from './useAdminReports'

/** onMounted（初回の一覧取得）が走るよう、コンポーネントの setup 内で呼ぶ。 */
function useAdminReports(options: Parameters<typeof useAdminReportsRaw>[0] = {}) {
  let result!: ReturnType<typeof useAdminReportsRaw>
  mount(
    defineComponent({
      setup() {
        result = useAdminReportsRaw(options)
        return () => null
      },
    }),
  )
  return result
}

/**
 * 通報の対応操作（CMP-260924-0011）。AC3〜AC6・AC8 の試練。
 * - AC3: 対応中の一時非表示は unhide-content、解決済みの復元は restore-content
 * - AC4: 0 件・null 列・メモ 0 件と取得失敗の区別
 * - AC5: ページ切替後の操作対象 ID、ページング境界
 * - AC6: 失敗でトースト・状態不変、連打で二重送信しない、更新成功後の再取得失敗
 * - AC8: クエリ status が不正値なら全件
 */
const { api, notify } = vi.hoisted(() => ({
  api: {
    getReports: vi.fn(),
    getReportStats: vi.fn(),
    getReportNotes: vi.fn(),
    createReportNote: vi.fn(),
    reviewReport: vi.fn(),
    resolveReport: vi.fn(),
    dismissReport: vi.fn(),
    escalateReport: vi.fn(),
    reopenReport: vi.fn(),
    hideContent: vi.fn(),
    unhideContent: vi.fn(),
    restoreContent: vi.fn(),
  },
  notify: { success: vi.fn(), error: vi.fn() },
}))
vi.mock('~/composables/useAdminReportApi', () => ({ useAdminReportApi: () => api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => notify }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))

const flush = () => new Promise((res) => setTimeout(res, 0))
const rep = (id: number, status = 'PENDING', extra: Record<string, unknown> = {}) => ({
  id,
  status,
  targetType: 'POST',
  reason: 'SPAM',
  createdAt: '2026-12-01T00:00:00Z',
  ...extra,
})
const pageOf = (ids: number[], total = ids.length) => ({ data: ids.map((i) => rep(i)), meta: { total } })

beforeEach(() => {
  vi.resetAllMocks()
  api.getReports.mockResolvedValue(pageOf([1, 2]))
  api.getReportStats.mockResolvedValue({ data: { pendingCount: 0 } })
  api.getReportNotes.mockResolvedValue({ data: [] })
  for (const k of ['reviewReport', 'resolveReport', 'dismissReport', 'escalateReport', 'reopenReport',
    'hideContent', 'unhideContent', 'restoreContent', 'createReportNote'] as const) {
    api[k].mockResolvedValue({})
  }
})

describe('AC8 クエリ status の解釈', () => {
  it('正しい値はそのまま、不正値・空・未指定・配列の不正は全件（null）', () => {
    expect(parseStatusQuery('PENDING')).toBe('PENDING')
    expect(parseStatusQuery(['REVIEWING', 'PENDING'])).toBe('REVIEWING')
    expect(parseStatusQuery('pending')).toBeNull()
    expect(parseStatusQuery('HACKED')).toBeNull()
    expect(parseStatusQuery('')).toBeNull()
    expect(parseStatusQuery(undefined)).toBeNull()
    expect(parseStatusQuery(null)).toBeNull()
    expect(parseStatusQuery(['x'])).toBeNull()
  })

  it('AC2: status=PENDING で開くと PENDING で一覧を取得し、絞り込み UI の値も PENDING', async () => {
    const r = useAdminReports({ initialStatus: 'PENDING' })
    await flush()
    expect(r.statusFilter.value).toBe('PENDING')
    expect(api.getReports).toHaveBeenCalledWith(expect.objectContaining({ status: 'PENDING', page: 0 }))
  })

  it('AC8: 不正値なら status 無しで全件を取得する', async () => {
    const r = useAdminReports({ initialStatus: 'NOPE' })
    await flush()
    expect(r.statusFilter.value).toBeNull()
    expect(api.getReports).toHaveBeenCalledWith(expect.objectContaining({ status: undefined }))
  })

  it('同一ページ内でクエリが変わったら絞り込みへ反映して取り直し、同値なら取り直さない', async () => {
    const r = useAdminReports({ initialStatus: 'PENDING' })
    await flush()
    api.getReports.mockClear()
    await r.applyStatusQuery('PENDING')
    expect(api.getReports).not.toHaveBeenCalled()
    await r.applyStatusQuery('RESOLVED')
    expect(r.statusFilter.value).toBe('RESOLVED')
    expect(api.getReports).toHaveBeenCalledWith(expect.objectContaining({ status: 'RESOLVED', page: 0 }))
  })
})

describe('AC3 対応の流れ', () => {
  it('未対応→レビュー開始→解決、別の通報を却下（それぞれの ID で API を呼び、一覧を取り直す）', async () => {
    const r = useAdminReports()
    await flush()
    await r.review(1)
    expect(api.reviewReport).toHaveBeenCalledWith(1)
    r.openResolve(rep(1, 'REVIEWING') as never)
    await r.resolve()
    expect(api.resolveReport).toHaveBeenCalledWith(1, expect.objectContaining({ actionType: 'WARNING' }))
    expect(r.showResolveDialog.value).toBe(false)
    await r.dismiss(2)
    expect(api.dismissReport).toHaveBeenCalledWith(2)
    expect(notify.success).toHaveBeenCalledTimes(3)
    expect(api.getReports).toHaveBeenCalledTimes(4) // 初回 + 3 操作
  })

  it('対応中の一時非表示は hide-content、解除は unhide-content（restore-content は呼ばない）', async () => {
    api.getReports.mockResolvedValue({ data: [rep(1, 'REVIEWING')], meta: { total: 1 } })
    const r = useAdminReports()
    await flush()
    await r.openDetail(r.reports.value[0]!)
    await r.hideContent(1)
    expect(api.hideContent).toHaveBeenCalledWith(1)
    expect(r.selectedReport.value?.contentHidden).toBe(true)
    expect(r.reports.value[0]?.contentHidden).toBe(true)
    await r.unhideContent(1)
    expect(api.unhideContent).toHaveBeenCalledWith(1)
    expect(api.restoreContent).not.toHaveBeenCalled()
    expect(r.selectedReport.value?.contentHidden).toBe(false)
    expect(r.selectedReport.value?.status).toBe('REVIEWING') // 通報の状態は変えない
  })

  it('解決済みの復元は restore-content。成功したら詳細を閉じて一覧を取り直す', async () => {
    api.getReports.mockResolvedValue({ data: [rep(3, 'RESOLVED')], meta: { total: 1 } })
    const r = useAdminReports()
    await flush()
    await r.openDetail(r.reports.value[0]!)
    api.getReports.mockClear()
    await r.restoreContent(3)
    expect(api.restoreContent).toHaveBeenCalledWith(3)
    expect(api.unhideContent).not.toHaveBeenCalled()
    expect(r.showDetailDialog.value).toBe(false)
    expect(api.getReports).toHaveBeenCalledTimes(1)
  })

  it('再読み込み後は BE が返す contentHidden が一覧にそのまま出る', async () => {
    api.getReports.mockResolvedValue({ data: [rep(1, 'REVIEWING', { contentHidden: true })], meta: { total: 1 } })
    const r = useAdminReports()
    await flush()
    expect(r.reports.value[0]?.contentHidden).toBe(true)
  })
})

describe('AC4 空・null・メモ', () => {
  it('0 件でも落ちず、総件数 0', async () => {
    api.getReports.mockResolvedValue({ data: [], meta: { total: 0 } })
    const r = useAdminReports()
    await flush()
    expect(r.reports.value).toEqual([])
    expect(r.totalRecords.value).toBe(0)
    expect(r.loading.value).toBe(false)
  })

  it('data・meta が欠けた応答でも落ちない', async () => {
    api.getReports.mockResolvedValue({})
    api.getReportStats.mockResolvedValue({})
    const r = useAdminReports()
    await flush()
    expect(r.reports.value).toEqual([])
    expect(r.totalRecords.value).toBe(0)
    expect(r.stats.value).toBeNull()
  })

  it('メモ 0 件は notesError=false、取得失敗は notesError=true（空表示に化けさせない）', async () => {
    const r = useAdminReports()
    await flush()
    await r.openDetail(rep(1) as never)
    expect(r.notes.value).toEqual([])
    expect(r.notesError.value).toBe(false)
    api.getReportNotes.mockRejectedValueOnce(new Error('boom'))
    await r.openDetail(rep(2) as never)
    expect(r.notes.value).toEqual([])
    expect(r.notesError.value).toBe(true)
  })

  it('別の通報を開いたとき前の通報のメモを引きずらない', async () => {
    api.getReportNotes.mockResolvedValueOnce({ data: [{ id: 9, note: 'A のメモ' }] })
    const r = useAdminReports()
    await flush()
    await r.openDetail(rep(1) as never)
    expect(r.notes.value).toHaveLength(1)
    api.getReportNotes.mockRejectedValueOnce(new Error('boom'))
    await r.openDetail(rep(2) as never)
    expect(r.notes.value).toEqual([])
  })

  it('メモ追加は成功したが再取得に失敗した場合、追加失敗とは言わずメモ取得失敗を出す', async () => {
    const r = useAdminReports()
    await flush()
    await r.openDetail(rep(1) as never)
    r.newNote.value = 'メモ'
    api.getReportNotes.mockRejectedValueOnce(new Error('boom'))
    await r.addNote()
    expect(api.createReportNote).toHaveBeenCalledWith(1, { note: 'メモ' })
    expect(notify.success).toHaveBeenCalledWith('admin_report.messages.note_added')
    expect(notify.error).not.toHaveBeenCalled()
    expect(r.notesError.value).toBe(true)
    expect(r.newNote.value).toBe('')
  })
})

describe('AC5 ページング', () => {
  it('2 ページ目へ切り替えたあと、その行の ID で操作される', async () => {
    api.getReports.mockImplementation(({ page }: { page: number }) =>
      Promise.resolve(page === 0 ? pageOf([1, 2], 21) : pageOf([21], 21)))
    const r = useAdminReports()
    await flush()
    r.onPage({ page: 1 })
    await flush()
    expect(api.getReports).toHaveBeenLastCalledWith(expect.objectContaining({ page: 1, size: 20 }))
    expect(r.reports.value.map((x) => x.id)).toEqual([21])
    await r.dismiss(r.reports.value[0]!.id)
    expect(api.dismissReport).toHaveBeenCalledWith(21)
    // 操作後の再取得は同じページ（2 ページ目）のまま
    expect(api.getReports).toHaveBeenLastCalledWith(expect.objectContaining({ page: 1 }))
  })

  it.each([
    [19, 19],
    [20, 20],
    [21, 21],
  ])('総件数 %i 件（19/20/21 境界）を totalRecords にそのまま反映する', async (total) => {
    api.getReports.mockResolvedValue({ data: [rep(1)], meta: { total } })
    const r = useAdminReports()
    await flush()
    expect(r.totalRecords.value).toBe(total)
  })

  it('絞り込みを変えると 1 ページ目に戻る', async () => {
    const r = useAdminReports()
    await flush()
    r.onPage({ page: 2 })
    await flush()
    r.statusFilter.value = 'RESOLVED'
    await r.onStatusFilterChange()
    expect(r.page.value).toBe(0)
  })
})

describe('AC6 失敗・二重送信', () => {
  it('更新に失敗したらエラートーストのみで、成功トースト・一覧再取得・ダイアログ操作をしない', async () => {
    const r = useAdminReports()
    await flush()
    api.getReports.mockClear()
    api.reviewReport.mockRejectedValueOnce(new Error('500'))
    await r.review(1)
    expect(notify.error).toHaveBeenCalledWith('admin_report.messages.review_failed')
    expect(notify.success).not.toHaveBeenCalled()
    expect(api.getReports).not.toHaveBeenCalled()

    r.openResolve(rep(1, 'REVIEWING') as never)
    api.resolveReport.mockRejectedValueOnce(new Error('500'))
    await r.resolve()
    expect(r.showResolveDialog.value).toBe(true) // 失敗時はダイアログを閉じない
  })

  it('非表示・解除の失敗は状態（contentHidden）を変えない', async () => {
    const r = useAdminReports()
    await flush()
    await r.openDetail(rep(1, 'REVIEWING', { contentHidden: false }) as never)
    api.hideContent.mockRejectedValueOnce(new Error('500'))
    await r.hideContent(1)
    expect(r.selectedReport.value?.contentHidden).toBe(false)
    expect(notify.error).toHaveBeenCalledWith('admin_report.messages.hide_failed')
    await r.openDetail(rep(1, 'REVIEWING', { contentHidden: true }) as never)
    api.unhideContent.mockRejectedValueOnce(new Error('500'))
    await r.unhideContent(1)
    expect(r.selectedReport.value?.contentHidden).toBe(true)
    expect(notify.error).toHaveBeenCalledWith('admin_report.messages.unhide_failed')
  })

  it('連打しても API は 1 回だけ（処理中は後続を受け付けず、終われば再び受け付ける）', async () => {
    let finish!: () => void
    api.reviewReport.mockImplementationOnce(() => new Promise<void>((res) => { finish = res }))
    const r = useAdminReports()
    await flush()
    const first = r.review(1)
    expect(r.acting.value).toBe(true)
    await r.review(1)
    await r.dismiss(1)
    expect(api.reviewReport).toHaveBeenCalledTimes(1)
    expect(api.dismissReport).not.toHaveBeenCalled()
    finish()
    await first
    expect(r.acting.value).toBe(false)
    await r.review(1)
    expect(api.reviewReport).toHaveBeenCalledTimes(2)
  })

  it('例外で終わっても処理中フラグが残らない', async () => {
    const r = useAdminReports()
    await flush()
    api.dismissReport.mockRejectedValueOnce(new Error('x'))
    await r.dismiss(1)
    expect(r.acting.value).toBe(false)
  })

  it('更新は成功したが再取得に失敗: 更新失敗とは言わず、取得失敗のトーストを出す', async () => {
    const r = useAdminReports()
    await flush()
    api.getReports.mockRejectedValueOnce(new Error('net'))
    await r.review(1)
    expect(notify.success).toHaveBeenCalledWith('admin_report.messages.review_started')
    expect(notify.error).toHaveBeenCalledTimes(1)
    expect(notify.error).toHaveBeenCalledWith('admin_report.messages.load_failed')
  })
})

describe('メモ・復元と開いている詳細の整合（検分指摘）', () => {
  it('メモ保存中に別の通報へ切り替わったら、入力欄の下書きとメモ一覧に触れない', async () => {
    let finish!: () => void
    api.createReportNote.mockImplementationOnce(() => new Promise<void>((res) => { finish = res }))
    const r = useAdminReports()
    await flush()
    await r.openDetail(rep(1) as never)
    r.newNote.value = 'A へのメモ'
    const saving = r.addNote()
    await r.openDetail(rep(2) as never)
    r.newNote.value = 'B の下書き'
    api.getReportNotes.mockClear()
    finish()
    await saving
    expect(r.newNote.value).toBe('B の下書き')
    expect(api.getReportNotes).not.toHaveBeenCalled()
    expect(notify.success).toHaveBeenCalledWith('admin_report.messages.note_added')
  })

  it('復元完了時、開いている詳細が復元対象でなければ閉じない（対象なら閉じる）', async () => {
    const r = useAdminReports()
    await flush()
    await r.openDetail(rep(5, 'RESOLVED') as never)
    await r.restoreContent(9)
    expect(r.showDetailDialog.value).toBe(true)
    await r.restoreContent(5)
    expect(r.showDetailDialog.value).toBe(false)
  })

  it('メモは読み込み中→完了で notesLoading が切り替わり、失敗後は retryNotes で取り直せる', async () => {
    let finish!: (v: { data: never[] }) => void
    api.getReportNotes.mockImplementationOnce(() => new Promise((res) => { finish = res }))
    const r = useAdminReports()
    await flush()
    const opening = r.openDetail(rep(1) as never)
    expect(r.notesLoading.value).toBe(true)
    finish({ data: [] })
    await opening
    expect(r.notesLoading.value).toBe(false)

    api.getReportNotes.mockRejectedValueOnce(new Error('boom'))
    await r.openDetail(rep(2) as never)
    expect(r.notesError.value).toBe(true)
    api.getReportNotes.mockResolvedValueOnce({ data: [{ id: 1, note: 'x' }] })
    await r.retryNotes()
    expect(api.getReportNotes).toHaveBeenLastCalledWith(2)
    expect(r.notesError.value).toBe(false)
    expect(r.notes.value).toHaveLength(1)
  })
})
