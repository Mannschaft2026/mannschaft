import type {
  AlertAcknowledgeRequest,
  AlertResponse,
  AllocationClosePeriodListResponse,
  AllocationCreateRequest,
  AllocationOptionKind,
  AllocationOptionsResponse,
  AllocationOptionStatus,
  AllocationProjectScope,
  AllocationListResponse,
  AllocationResponse,
  AllocationUpdateRequest,
  ClosePeriodListResponse,
  ClosingSettingChangeRequest,
  ClosingSettingsResponse,
  ConfirmedConsumptionListResponse,
  ConfirmedConsumptionReleaseResponse,
  ConsumptionSummaryResponse,
  FailedEventResponse,
  FailedEventStatus,
  MonthlyCloseCorrectionRequest,
  MonthlyCloseCorrectionResponse,
  MonthlyCloseRequest,
  MonthlyCloseResponse,
  MonthlyCloseReversalRequest,
  RequiredSlotsRequest,
  RequiredSlotsResponse,
  TodoBudgetLinkCreateRequest,
  TodoBudgetLinkResponse,
  UncountedShiftsResponse,
} from '~/types/shiftBudget'
import type { CorrectionHistoryPage } from '~/utils/shiftBudgetCorrection'

/**
 * F08.7 シフト予算管理 API クライアント（Phase 10-γ）。
 *
 * <p>設計書 docs/features/F08.7_shift_budget_integration.md (v1.3) §6.1 / §6.2 に準拠。
 * 全 API は {@code X-Organization-Id} ヘッダで組織スコープを強制する（多テナント分離）ため、
 * 呼び出し側は {@code organizationId} を必ず指定する。逆算 API のみヘッダ不要。</p>
 *
 * <p>Phase 範囲:</p>
 * <ul>
 *   <li>Phase 9-α: 予算→必要シフト枠数の逆算</li>
 *   <li>Phase 9-β: 予算割当 CRUD（楽観ロック）</li>
 *   <li>Phase 9-γ: TODO/プロジェクト 予算紐付</li>
 *   <li>Phase 9-δ 第2段: 閾値超過警告 + 月次締め手動起動</li>
 *   <li>Phase 9-δ 第3段: 消化サマリ（BudgetView マスキング対応）</li>
 *   <li>Phase 10-β: 失敗イベント管理</li>
 * </ul>
 */
export function useShiftBudgetApi() {
  const api = useApi()
  const BASE = '/api/v1/shift-budget'
  const TODO_LINK_BASE = '/api/v1/todo-budget/links'

  /**
   * 共通: 組織スコープヘッダを生成。
   */
  function orgHeaders(organizationId: number): Record<string, string> {
    return { 'X-Organization-Id': String(organizationId) }
  }

  // ===== 逆算 API（Phase 9-α。team_id 指定時は組織ヘッダ必須） =====

  /**
   * 予算→必要シフト枠数を逆算する。
   * 設計書 §4.1 / §6.2.2。ステートレス計算（DB 書き込みなし）。
   * チームは複数の組織に加盟しうるため、team_id 指定時は予算の組織を明示する（F01.2.1）。
   */
  async function calculateRequiredSlots(
    request: RequiredSlotsRequest,
    organizationId?: number,
  ): Promise<RequiredSlotsResponse> {
    const res = await api<{ data: RequiredSlotsResponse }>(`${BASE}/calc/required-slots`, {
      method: 'POST',
      headers: organizationId ? orgHeaders(organizationId) : undefined,
      body: request,
    })
    return res.data
  }

  // ===== 割当 CRUD（Phase 9-β） =====

  /**
   * シフト予算割当一覧を取得する（ページング）。
   */
  async function listAllocations(
    organizationId: number,
    page = 0,
    size = 20,
  ): Promise<AllocationListResponse> {
    const query = new URLSearchParams()
    query.set('page', String(page))
    query.set('size', String(size))
    const res = await api<{ data: AllocationListResponse }>(
      `${BASE}/allocations?${query.toString()}`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  /** 作成フォームに表示する、現在の組織で選択可能な候補を取得する。 */
  async function getAllocationOptions(
    organizationId: number,
    kind: AllocationOptionKind,
    options: {
      fiscalYearId?: number
      projectScope?: AllocationProjectScope
      teamId?: number
      status?: AllocationOptionStatus
      page?: number
      size?: number
    } = {},
  ): Promise<AllocationOptionsResponse> {
    const query = new URLSearchParams({ kind, page: String(options.page ?? 0), size: String(options.size ?? 20) })
    if (options.fiscalYearId !== undefined) query.set('fiscalYearId', String(options.fiscalYearId))
    if (options.projectScope !== undefined) query.set('projectScope', options.projectScope)
    if (options.teamId !== undefined) query.set('teamId', String(options.teamId))
    if (options.status !== undefined) query.set('status', options.status)
    const res = await api<{ data: AllocationOptionsResponse }>(`${BASE}/allocations/options?${query.toString()}`, {
      headers: orgHeaders(organizationId),
    })
    return res.data
  }

  /**
   * シフト予算割当を作成する（BUDGET_ADMIN 必須）。
   */
  async function createAllocation(
    organizationId: number,
    request: AllocationCreateRequest,
  ): Promise<AllocationResponse> {
    const res = await api<{ data: AllocationResponse }>(`${BASE}/allocations`, {
      method: 'POST',
      headers: orgHeaders(organizationId),
      body: request,
    })
    return res.data
  }

  /**
   * シフト予算割当の詳細を取得する。
   */
  async function getAllocation(
    organizationId: number,
    id: number,
  ): Promise<AllocationResponse> {
    const res = await api<{ data: AllocationResponse }>(`${BASE}/allocations/${id}`, {
      headers: orgHeaders(organizationId),
    })
    return res.data
  }

  /**
   * シフト予算割当を更新する（楽観ロック / BUDGET_ADMIN 必須）。
   */
  async function updateAllocation(
    organizationId: number,
    id: number,
    request: AllocationUpdateRequest,
  ): Promise<AllocationResponse> {
    const res = await api<{ data: AllocationResponse }>(`${BASE}/allocations/${id}`, {
      method: 'PUT',
      headers: orgHeaders(organizationId),
      body: request,
    })
    return res.data
  }

  /**
   * シフト予算割当を論理削除する（BUDGET_ADMIN 必須）。
   */
  async function deleteAllocation(organizationId: number, id: number): Promise<void> {
    await api(`${BASE}/allocations/${id}`, {
      method: 'DELETE',
      headers: orgHeaders(organizationId),
    })
  }

  /**
   * 割当の確定済み消化の一覧と解除可否を取得する（BUDGET_ADMIN。CMP-260910-1558）。
   */
  async function listConfirmedConsumptions(
    organizationId: number,
    allocationId: number,
  ): Promise<ConfirmedConsumptionListResponse> {
    const res = await api<{ data: ConfirmedConsumptionListResponse }>(
      `${BASE}/allocations/${allocationId}/confirmed-consumptions`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  /**
   * 会計未計上の確定済み消化を解除する（BUDGET_ADMIN・理由必須。CMP-260910-1558）。
   * 会計計上済みの割当は 409 SHIFT_BUDGET_034 で拒否される。
   */
  async function releaseConfirmedConsumptions(
    organizationId: number,
    allocationId: number,
    reason: string,
  ): Promise<ConfirmedConsumptionReleaseResponse> {
    const res = await api<{ data: ConfirmedConsumptionReleaseResponse }>(
      `${BASE}/allocations/${allocationId}/confirmed-consumptions/release`,
      { method: 'POST', headers: orgHeaders(organizationId), body: { reason } },
    )
    return res.data
  }

  /**
   * 割当の消化サマリを取得する。
   * BUDGET_ADMIN 保有時のみ {@code by_user} に実データが入る。
   */
  async function getConsumptionSummary(
    organizationId: number,
    allocationId: number,
  ): Promise<ConsumptionSummaryResponse> {
    const res = await api<{ data: ConsumptionSummaryResponse }>(
      `${BASE}/allocations/${allocationId}/consumption-summary`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  // ===== TODO 紐付（Phase 9-γ） =====

  /**
   * TODO/プロジェクトと予算割当を紐付ける。
   */
  async function createTodoBudgetLink(
    organizationId: number,
    request: TodoBudgetLinkCreateRequest,
  ): Promise<TodoBudgetLinkResponse> {
    const res = await api<{ data: TodoBudgetLinkResponse }>(TODO_LINK_BASE, {
      method: 'POST',
      headers: orgHeaders(organizationId),
      body: request,
    })
    return res.data
  }

  /**
   * TODO/プロジェクトの予算紐付を削除する。
   */
  async function deleteTodoBudgetLink(organizationId: number, id: number): Promise<void> {
    await api(`${TODO_LINK_BASE}/${id}`, {
      method: 'DELETE',
      headers: orgHeaders(organizationId),
    })
  }

  // ===== 警告（Phase 9-δ 第2段） =====

  /**
   * 閾値超過警告の一覧を取得する（新しい順）。
   */
  async function listAlerts(
    organizationId: number,
    page = 0,
    size = 20,
  ): Promise<AlertResponse[]> {
    const query = new URLSearchParams()
    query.set('page', String(page))
    query.set('size', String(size))
    const res = await api<{ data: AlertResponse[] }>(`${BASE}/alerts?${query.toString()}`, {
      headers: orgHeaders(organizationId),
    })
    return res.data
  }

  /**
   * 警告に対して承認応答する（BUDGET_ADMIN 必須）。
   */
  async function acknowledgeAlert(
    organizationId: number,
    id: number,
    request?: AlertAcknowledgeRequest,
  ): Promise<AlertResponse> {
    const res = await api<{ data: AlertResponse }>(`${BASE}/alerts/${id}/acknowledge`, {
      method: 'POST',
      headers: orgHeaders(organizationId),
      body: request ?? {},
    })
    return res.data
  }

  // ===== 月次締め（Phase 9-δ 第2段 + 10-β 拡張） =====

  /**
   * 月次締めバッチを手動起動する（BUDGET_ADMIN 必須）。
   * 注意: このエンドポイントは X-Organization-Id ヘッダではなくボディ内 organization_id を使う。
   */
  async function executeMonthlyClose(
    request: MonthlyCloseRequest,
  ): Promise<MonthlyCloseResponse> {
    const res = await api<{ data: MonthlyCloseResponse }>(`${BASE}/monthly-close`, {
      method: 'POST',
      body: request,
    })
    return res.data
  }

  // ===== 締め日・締め期間（CMP-260909-2152 PR-α） =====

  /**
   * 組織の締め日設定と変更履歴を取得する（BUDGET_VIEW 以上）。
   */
  async function getClosingSettings(organizationId: number): Promise<ClosingSettingsResponse> {
    const res = await api<{ data: ClosingSettingsResponse }>(`${BASE}/closing-settings`, {
      headers: orgHeaders(organizationId),
    })
    return res.data
  }

  /**
   * 締め日を変更する（BUDGET_ADMIN 必須）。最新の設定を返す。
   * 組織は X-Organization-Id で渡すため、ボディに organization_id を入れない。
   */
  async function changeClosingSetting(
    organizationId: number,
    request: ClosingSettingChangeRequest,
  ): Promise<ClosingSettingsResponse> {
    const res = await api<{ data: ClosingSettingsResponse }>(`${BASE}/closing-settings/changes`, {
      method: 'POST',
      headers: orgHeaders(organizationId),
      body: request,
    })
    return res.data
  }

  /**
   * 組織の締め期間一覧を取得する。from / to は期間キー（YYYY-MM、範囲は 36 か月以内）。
   */
  async function listClosePeriods(
    organizationId: number,
    from: string,
    to: string,
  ): Promise<ClosePeriodListResponse> {
    const query = new URLSearchParams()
    query.set('from', from)
    query.set('to', to)
    const res = await api<{ data: ClosePeriodListResponse }>(
      `${BASE}/close-periods?${query.toString()}`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  /**
   * 割当と重なる締め期間の一覧を取得する（組織 BUDGET_VIEW。期間キーは締め日に従う。暦月とは限らない）。
   */
  async function listAllocationClosePeriods(
    organizationId: number,
    allocationId: number,
  ): Promise<AllocationClosePeriodListResponse> {
    const res = await api<{ data: AllocationClosePeriodListResponse }>(
      `${BASE}/allocations/${allocationId}/close-periods`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  // ===== 月次締め後の訂正（CMP-260909-2152） =====

  /**
   * 締め済み月で、確定明細も追加済み明細も無い勤務（締め後に未計上の勤務）を取得する（BUDGET_ADMIN 必須）。
   * @param yearMonth YYYY-MM
   */
  async function listUncountedShifts(
    organizationId: number,
    allocationId: number,
    yearMonth: string,
  ): Promise<UncountedShiftsResponse> {
    const res = await api<{ data: UncountedShiftsResponse }>(
      `${BASE}/allocations/${allocationId}/monthly-closes/${yearMonth}/uncounted-shifts`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  /**
   * 締め後訂正（追加・修正・取消）を登録する（BUDGET_ADMIN 必須）。
   * 同じ command_id の再送は冪等（保存済みの結果が返る）。
   */
  async function createMonthlyCloseCorrection(
    organizationId: number,
    allocationId: number,
    yearMonth: string,
    request: MonthlyCloseCorrectionRequest,
  ): Promise<MonthlyCloseCorrectionResponse> {
    const res = await api<{ data: MonthlyCloseCorrectionResponse }>(
      `${BASE}/allocations/${allocationId}/monthly-closes/${yearMonth}/corrections`,
      { method: 'POST', headers: orgHeaders(organizationId), body: request },
    )
    return res.data
  }

  /**
   * 締め後訂正の履歴と締めの事実を取得する（BUDGET_VIEW 以上。閲覧のみには時間・時給・金額が null）。
   */
  async function listMonthlyCloseCorrections(
    organizationId: number,
    allocationId: number,
    yearMonth: string,
    page = 0,
    size = 100,
  ): Promise<CorrectionHistoryPage> {
    const res = await api<{ data: CorrectionHistoryPage }>(
      `${BASE}/allocations/${allocationId}/monthly-closes/${yearMonth}/corrections?page=${page}&size=${size}`,
      { headers: orgHeaders(organizationId) },
    )
    return res.data
  }

  /**
   * 訂正を取り消す（BUDGET_ADMIN 必須）。明細の最新の訂正だけが対象。同じ command_id の再送は冪等。
   */
  async function reverseMonthlyCloseCorrection(
    organizationId: number,
    allocationId: number,
    yearMonth: string,
    correctionId: string,
    request: MonthlyCloseReversalRequest,
  ): Promise<MonthlyCloseCorrectionResponse> {
    const res = await api<{ data: MonthlyCloseCorrectionResponse }>(
      `${BASE}/allocations/${allocationId}/monthly-closes/${yearMonth}/corrections/${correctionId}/reversals`,
      { method: 'POST', headers: orgHeaders(organizationId), body: request },
    )
    return res.data
  }

  // ===== 失敗イベント（Phase 10-β） =====

  /**
   * 失敗イベント一覧を取得する（status で絞り込み可、新しい順）。
   */
  async function listFailedEvents(
    organizationId: number,
    status?: FailedEventStatus | null,
    page = 0,
    size = 20,
    signal?: AbortSignal,
  ): Promise<FailedEventResponse[]> {
    const query = new URLSearchParams()
    if (status) query.set('status', status)
    query.set('page', String(page))
    query.set('size', String(size))
    const res = await api<{ data: FailedEventResponse[] }>(
      `${BASE}/failed-events?${query.toString()}`,
      { headers: orgHeaders(organizationId), signal },
    )
    return res.data
  }

  /**
   * 失敗イベントを手動で再実行する（BUDGET_ADMIN 必須、EXHAUSTED にも適用可）。
   */
  async function retryFailedEvent(
    organizationId: number,
    id: number,
    signal?: AbortSignal,
  ): Promise<FailedEventResponse> {
    const res = await api<{ data: FailedEventResponse }>(
      `${BASE}/failed-events/${id}/retry`,
      { method: 'POST', headers: orgHeaders(organizationId), signal },
    )
    return res.data
  }

  /**
   * 失敗イベントを手動補正済としてマークする（BUDGET_ADMIN 必須）。
   */
  async function resolveFailedEvent(
    organizationId: number,
    id: number,
    signal?: AbortSignal,
  ): Promise<FailedEventResponse> {
    const res = await api<{ data: FailedEventResponse }>(
      `${BASE}/failed-events/${id}/resolve`,
      { method: 'POST', headers: orgHeaders(organizationId), signal },
    )
    return res.data
  }

  return {
    // 逆算
    calculateRequiredSlots,
    // 割当 CRUD
    listAllocations,
    getAllocationOptions,
    createAllocation,
    getAllocation,
    updateAllocation,
    deleteAllocation,
    listConfirmedConsumptions,
    releaseConfirmedConsumptions,
    getConsumptionSummary,
    // TODO 紐付
    createTodoBudgetLink,
    deleteTodoBudgetLink,
    // 警告
    listAlerts,
    acknowledgeAlert,
    // 月次締め
    executeMonthlyClose,
    // 締め日・締め期間
    getClosingSettings,
    changeClosingSetting,
    listClosePeriods,
    listAllocationClosePeriods,
    // 月次締め後の訂正
    listUncountedShifts,
    createMonthlyCloseCorrection,
    listMonthlyCloseCorrections,
    reverseMonthlyCloseCorrection,
    // 失敗イベント
    listFailedEvents,
    retryFailedEvent,
    resolveFailedEvent,
  }
}
