import type {
  ReportResponse,
  ReportStatsResponse,
  InternalNoteResponse,
} from '~/types/admin-report'

interface ResolveForm {
  actionType: string
  note: string
  guidelineSection: string
}

interface EscalateForm {
  reason: string
  guidelineSection: string
}

/** 絞り込みに使える通報ステータス（BE の ReportStatus 名）。 */
export const REPORT_STATUS_VALUES = ['PENDING', 'REVIEWING', 'ESCALATED', 'RESOLVED', 'DISMISSED'] as const

/**
 * クエリ `?status=` の値を絞り込み初期値へ解釈する。
 * 配列（`?status=A&status=B`）は先頭を採る。未指定・空・不正値は null（全件）。
 */
export function parseStatusQuery(raw: unknown): string | null {
  const v = Array.isArray(raw) ? raw[0] : raw
  return typeof v === 'string' && (REPORT_STATUS_VALUES as readonly string[]).includes(v) ? v : null
}

export function useAdminReports(options: { initialStatus?: unknown } = {}) {
  const adminReportApi = useAdminReportApi()
  const { success, error: showError } = useNotification()
  const { t } = useI18n()

  const reports = ref<ReportResponse[]>([])
  const stats = ref<ReportStatsResponse | null>(null)
  const loading = ref(true)
  const totalRecords = ref(0)
  const page = ref(0)
  const selectedReport = ref<ReportResponse | null>(null)
  const showDetailDialog = ref(false)
  const notes = ref<InternalNoteResponse[]>([])
  // メモ取得に失敗したら true。空配列（メモ 0 件）と取得失敗を画面で区別するために持つ。
  const notesError = ref(false)
  // メモ取得中。読み込み中・0 件・失敗を画面で区別する。
  const notesLoading = ref(false)
  // 更新系操作の処理中フラグ。連打・二重送信を防ぐ（ボタンの loading/disabled にも使う）。
  const acting = ref(false)
  const newNote = ref('')
  const showResolveDialog = ref(false)
  const resolveForm = ref<ResolveForm>({ actionType: 'WARNING', note: '', guidelineSection: '' })
  const showEscalateDialog = ref(false)
  const escalateForm = ref<EscalateForm>({ reason: '', guidelineSection: '' })

  // ステータス絞り込み。BE の `GET /api/v1/system-admin/reports?status=` が解釈する（CMP-260916-0053）。
  // null は全ステータス。
  const statusFilter = ref<string | null>(parseStatusQuery(options.initialStatus))
  const statusOptions = [
    { value: 'PENDING', labelKey: 'admin_report.stats.pending' },
    { value: 'REVIEWING', labelKey: 'admin_report.stats.reviewing' },
    { value: 'ESCALATED', labelKey: 'admin_report.stats.escalated' },
    { value: 'RESOLVED', labelKey: 'admin_report.stats.resolved' },
    { value: 'DISMISSED', labelKey: 'admin_report.stats.dismissed' },
  ]

  // 要求番号。最後に発行した要求の応答だけを反映し、古い応答の後着で一覧・総件数を上書きしない。
  let requestSeq = 0

  async function load() {
    const seq = ++requestSeq
    loading.value = true
    try {
      const [reportsRes, statsRes] = await Promise.all([
        adminReportApi.getReports({
          page: page.value,
          size: 20,
          status: statusFilter.value ?? undefined,
        }),
        adminReportApi.getReportStats(),
      ])
      if (seq !== requestSeq) return
      reports.value = reportsRes.data ?? []
      totalRecords.value = reportsRes.meta?.total ?? 0
      stats.value = statsRes.data ?? null
    } catch {
      if (seq !== requestSeq) return
      showError(t('admin_report.messages.load_failed'))
    } finally {
      if (seq === requestSeq) loading.value = false
    }
  }

  /** 更新系操作の共通ガード。処理中は新しい操作を受け付けない。 */
  async function guarded(fn: () => Promise<void>) {
    if (acting.value) return
    acting.value = true
    try {
      await fn()
    } finally {
      acting.value = false
    }
  }

  // 詳細ダイアログのメモ取得の要求番号。別の通報へ素早く切り替えたとき、古い応答で上書きしない。
  let detailSeq = 0

  async function fetchNotes(reportId: number) {
    const seq = ++detailSeq
    notesLoading.value = true
    try {
      const res = await adminReportApi.getReportNotes(reportId)
      if (seq !== detailSeq) return
      notes.value = res.data ?? []
      notesError.value = false
    } catch {
      if (seq !== detailSeq) return
      notes.value = []
      notesError.value = true
    } finally {
      if (seq === detailSeq) notesLoading.value = false
    }
  }

  /** メモ取得の再試行（開いている詳細の通報に対して取り直す）。 */
  function retryNotes() {
    const target = selectedReport.value
    if (!target) return Promise.resolve()
    return fetchNotes(target.id)
  }

  async function openDetail(report: ReportResponse) {
    selectedReport.value = report
    notes.value = []
    notesError.value = false
    showDetailDialog.value = true
    await fetchNotes(report.id)
  }

  function addNote() {
    return guarded(async () => {
      const target = selectedReport.value
      const text = newNote.value
      if (!target || !text.trim()) return
      try {
        await adminReportApi.createReportNote(target.id, { note: text })
      } catch {
        showError(t('admin_report.messages.note_add_failed'))
        return
      }
      success(t('admin_report.messages.note_added'))
      // 保存中に別の通報へ切り替わっていたら、入力欄（別通報の下書き）やメモ一覧には触らない。
      if (!showDetailDialog.value || selectedReport.value?.id !== target.id) return
      newNote.value = ''
      // 追加は成功済み。再取得の失敗は「追加失敗」ではなく「メモ取得失敗」として表に出す。
      await fetchNotes(target.id)
    })
  }

  /**
   * 状態を変える API を実行し、成功なら成功トーストと一覧の再取得、失敗ならトーストのみ（状態は不変）。
   * 再取得（load）は自前で失敗を表示するため、更新自体の失敗とは混ざらない。
   */
  function mutate(
    call: () => Promise<unknown>,
    messages: { ok: string; ng: string },
    after?: () => void,
  ) {
    return guarded(async () => {
      try {
        await call()
      } catch {
        showError(t(messages.ng))
        return
      }
      success(t(messages.ok))
      after?.()
      await load()
    })
  }

  function review(id: number) {
    return mutate(() => adminReportApi.reviewReport(id), {
      ok: 'admin_report.messages.review_started',
      ng: 'admin_report.messages.review_failed',
    })
  }

  function openResolve(report: ReportResponse) {
    selectedReport.value = report
    resolveForm.value = { actionType: 'WARNING', note: '', guidelineSection: '' }
    showResolveDialog.value = true
  }

  function resolve() {
    const target = selectedReport.value
    if (!target) return Promise.resolve()
    return mutate(
      () => adminReportApi.resolveReport(target.id, resolveForm.value),
      { ok: 'admin_report.messages.resolved', ng: 'admin_report.messages.resolve_failed' },
      () => {
        showResolveDialog.value = false
      },
    )
  }

  function dismiss(id: number) {
    return mutate(() => adminReportApi.dismissReport(id), {
      ok: 'admin_report.messages.dismissed',
      ng: 'admin_report.messages.dismiss_failed',
    })
  }

  function openEscalate(report: ReportResponse) {
    selectedReport.value = report
    escalateForm.value = { reason: '', guidelineSection: '' }
    showEscalateDialog.value = true
  }

  function escalate() {
    const target = selectedReport.value
    if (!target) return Promise.resolve()
    return mutate(
      () => adminReportApi.escalateReport(target.id, escalateForm.value),
      { ok: 'admin_report.messages.escalated', ng: 'admin_report.messages.escalate_failed' },
      () => {
        showEscalateDialog.value = false
      },
    )
  }

  function reopen(id: number) {
    return mutate(() => adminReportApi.reopenReport(id), {
      ok: 'admin_report.messages.reopened',
      ng: 'admin_report.messages.reopen_failed',
    })
  }

  /** 非表示状態を選択中の通報と一覧の該当行へ反映する（BE が返す contentHidden と同じ値）。 */
  function applyContentHidden(id: number, hidden: boolean) {
    if (selectedReport.value?.id === id) {
      selectedReport.value = { ...selectedReport.value, contentHidden: hidden }
    }
    reports.value = reports.value.map((r) => (r.id === id ? { ...r, contentHidden: hidden } : r))
  }

  /** 一時非表示（PATCH hide-content）。解決済みの通報には使わない。 */
  function hideContent(id: number) {
    return guarded(async () => {
      try {
        await adminReportApi.hideContent(id)
      } catch {
        showError(t('admin_report.messages.hide_failed'))
        return
      }
      success(t('admin_report.messages.content_hidden'))
      applyContentHidden(id, true)
    })
  }

  /** 対応中（非 RESOLVED）の一時非表示の解除（PATCH unhide-content）。通報の状態は変えない。 */
  function unhideContent(id: number) {
    return guarded(async () => {
      try {
        await adminReportApi.unhideContent(id)
      } catch {
        showError(t('admin_report.messages.unhide_failed'))
        return
      }
      success(t('admin_report.messages.content_unhidden'))
      applyContentHidden(id, false)
    })
  }

  /** 解決済み（RESOLVED）の復元（PATCH restore-content）。通報は再オープンされるため一覧を取り直す。 */
  function restoreContent(id: number) {
    return mutate(
      () => adminReportApi.restoreContent(id),
      { ok: 'admin_report.messages.content_restored', ng: 'admin_report.messages.restore_failed' },
      () => {
        // 開いている詳細が復元対象のときだけ閉じる（別の通報を開いていたら触らない）。
        if (selectedReport.value?.id === id) showDetailDialog.value = false
      },
    )
  }

  function statusSeverity(status: string) {
    switch (status) {
      case 'PENDING':
        return 'danger'
      case 'REVIEWING':
      case 'ESCALATED':
        return 'warn'
      case 'RESOLVED':
        return 'success'
      default:
        return 'secondary'
    }
  }

  /** クエリ `status` が変わったとき（同一ページ内遷移）に絞り込みへ反映して取り直す。 */
  function applyStatusQuery(raw: unknown) {
    const next = parseStatusQuery(raw)
    if (next === statusFilter.value) return Promise.resolve()
    statusFilter.value = next
    return onStatusFilterChange()
  }

  function onStatusFilterChange() {
    page.value = 0
    return load()
  }

  function onPage(event: { page: number }) {
    page.value = event.page
    load()
  }

  onMounted(load)

  return {
    reports,
    stats,
    loading,
    totalRecords,
    page,
    selectedReport,
    showDetailDialog,
    notes,
    notesError,
    notesLoading,
    retryNotes,
    acting,
    newNote,
    showResolveDialog,
    resolveForm,
    showEscalateDialog,
    escalateForm,
    openDetail,
    addNote,
    review,
    openResolve,
    resolve,
    dismiss,
    openEscalate,
    escalate,
    reopen,
    hideContent,
    unhideContent,
    restoreContent,
    statusSeverity,
    statusFilter,
    statusOptions,
    onStatusFilterChange,
    applyStatusQuery,
    onPage,
  }
}
