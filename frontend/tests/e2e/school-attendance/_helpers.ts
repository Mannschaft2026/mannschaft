import type { Page, Route } from '@playwright/test'
import type {
  DailyAttendanceResponse,
  DailyRollCallSummary,
  CandidateItem,
  PeriodAttendanceSummary,
  TransitionAlertResponse,
  TransitionAlertListResponse,
  FamilyAttendanceNoticeResponse,
  FamilyNoticeListResponse,
  MonthlyStatisticsResponse,
  AtRiskStudentResponse,
  EvaluationStatus,
  AttendanceRequirementEvaluation,
  DisclosedEvaluationResponse,
  DisclosureResponse,
} from '../../../app/types/school'

/**
 * F03.13 Phase 8 学校出欠 E2E 共通ヘルパー。
 *
 * <p>役割:</p>
 * <ul>
 *   <li>教師・生徒・保護者の 3 ロールごとの認証注入（{@link loginAsTeacher} / {@link loginAsStudent} / {@link loginAsGuardian}）</li>
 *   <li>未モック API を 404 で握る catch-all（{@link mockCatchAllApis}）</li>
 *   <li>BE DTO 準拠の fixture builder（{@link buildDailyAttendanceRecord} 等）</li>
 *   <li>ジョブ別のリクエストキャプチャ付き API モック（{@link mockGetDailyAttendance} 等）</li>
 * </ul>
 *
 * <p>方針:</p>
 * <ul>
 *   <li>care-events / job-matching の {@code _helpers.ts} を踏襲（後勝ち page.route ＋ fixture 関数生成）</li>
 *   <li>後続 spec（足軽 B/C/D）は本ファイルを import して spec を実装する</li>
 *   <li>{@code captured} は {@code { lastBody: unknown }} を渡すと {@code postDataJSON()} で記録する</li>
 *   <li>未モック分は {@link mockCatchAllApis} が 404 で fail-fast する設計</li>
 * </ul>
 */

// ---------------------------------------------------------------------------
// 既定 ID 定数（spec から参照されるが、上書きしたい場合は引数で渡す）
// ---------------------------------------------------------------------------

export const DEFAULT_TEAM_ID = 1
export const TEACHER_USER_ID = 1
export const STUDENT_USER_ID_1 = 101
export const STUDENT_USER_ID_2 = 102
export const STUDENT_USER_ID_3 = 103
export const GUARDIAN_USER_ID = 201
export const DEFAULT_DATE = '2026-05-01'

// ---------------------------------------------------------------------------
// 認証注入
// ---------------------------------------------------------------------------

/**
 * 認証ペイロードを localStorage に注入する内部実装。
 *
 * <p>{@code addInitScript} で各ページロード時に確実に流し込む。
 * care-events のヘルパと同じ流儀で {@code accessToken} / {@code refreshToken} /
 * {@code currentUser} の 3 点を入れる。</p>
 */
async function injectAuth(
  page: Page,
  payload: { id: number; email: string; displayName: string; role: string },
): Promise<void> {
  await page.addInitScript((args) => {
    localStorage.setItem(
      'accessToken',
      'eyJhbGciOiJIUzM4NCJ9.e2UyZV90ZXN0X3VzZXJ9.placeholder_for_e2e',
    )
    localStorage.setItem('refreshToken', 'e2e-refresh-token-placeholder')
    localStorage.setItem(
      'currentUser',
      JSON.stringify({
        id: args.id,
        email: args.email,
        displayName: args.displayName,
        profileImageUrl: null,
        role: args.role,
      }),
    )
  }, payload)
}

/** 教師（ADMIN ロール）としてログイン済み状態をセットアップする。 */
export async function loginAsTeacher(
  page: Page,
  opts?: { teamId?: number },
): Promise<void> {
  await injectAuth(page, {
    id: TEACHER_USER_ID,
    email: 'e2e-teacher@example.com',
    displayName: 'e2e_teacher',
    role: 'ADMIN',
  })
  void opts?.teamId
}

/** 生徒（MEMBER ロール）としてログイン済み状態をセットアップする。 */
export async function loginAsStudent(
  page: Page,
  opts?: { userId?: number },
): Promise<void> {
  const userId = opts?.userId ?? STUDENT_USER_ID_1
  await injectAuth(page, {
    id: userId,
    email: `e2e-student-${userId}@example.com`,
    displayName: `e2e_student_${userId}`,
    role: 'MEMBER',
  })
}

/** 保護者（MEMBER ロール）としてログイン済み状態をセットアップする。 */
export async function loginAsGuardian(
  page: Page,
  opts?: { userId?: number },
): Promise<void> {
  const userId = opts?.userId ?? GUARDIAN_USER_ID
  await injectAuth(page, {
    id: userId,
    email: `e2e-guardian-${userId}@example.com`,
    displayName: `e2e_guardian_${userId}`,
    role: 'MEMBER',
  })
}

// ---------------------------------------------------------------------------
// catch-all
// ---------------------------------------------------------------------------

/**
 * すべての `/api/v1/**` を 404 で fulfill する catch-all。
 *
 * <p>spec ごとの {@code beforeEach} でまず本関数を呼び、その後に個別 mock を
 * 上書き登録する（Playwright は後勝ち）。未モックエンドポイントを叩いた場合は
 * 404 で即時失敗するため、テストの bug を握りつぶさない。</p>
 */
export async function mockCatchAllApis(page: Page): Promise<void> {
  await page.route('**/api/v1/**', async (route) => {
    await route.fulfill({
      status: 404,
      contentType: 'application/json',
      body: JSON.stringify({
        error: { code: 'NOT_MOCKED', message: 'No mock registered for this endpoint' },
      }),
    })
  })
  // CMP-261001-0630 AC-18: 教員用画面は権限判定 API の結果で出し分ける。
  // 既存 spec は教員（全権限あり）前提のため既定で全 true を返す（個別 spec が後勝ちで上書き可）
  await mockAttendancePermissions(page, {})
  // school-attendance はチーム永続シェル配下でも描画される。画面固有のモックが
  // シェルの主 API を 404 にしてエラー画面へ落とさないよう、最小のチーム情報と権限を返す。
  await page.route('**/api/v1/teams/*/me/permissions', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: { roleName: 'ADMIN', permissions: [], scopeAdmin: true } }),
    })
  })
  await page.route('**/api/v1/teams/1', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: {
          id: String(DEFAULT_TEAM_ID),
          slug: String(DEFAULT_TEAM_ID),
          numericId: DEFAULT_TEAM_ID,
          basicInfo: { name: 'E2E team' },
          location: { template: 'CLASS' },
          visibility: { visibility: 'PUBLIC' },
        },
      }),
    })
  })
}

export interface AttendancePermissionsMock {
  canView?: boolean
  canRecordDaily?: boolean
  canRecordPeriod?: boolean
  /** 指定すると権限判定 API 自体をこの HTTP ステータスで失敗させる（403 検証用） */
  status?: number
}

/**
 * GET /api/v1/teams/{teamId}/attendance/permissions をモック（AC-18）。
 * 未指定の項目は true（教員）。権限なしは全項目 false で 200 を返す BE 仕様に合わせる。
 */
export async function mockAttendancePermissions(
  page: Page,
  perms: AttendancePermissionsMock,
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/permissions', async (route) => {
    if (perms.status && perms.status >= 400) {
      await route.fulfill({
        status: perms.status,
        contentType: 'application/json',
        body: JSON.stringify({ error: { code: 'COMMON_002', message: 'forbidden' } }),
      })
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: {
          teamId: DEFAULT_TEAM_ID,
          canView: perms.canView ?? true,
          canRecordDaily: perms.canRecordDaily ?? true,
          canRecordPeriod: perms.canRecordPeriod ?? true,
        },
      }),
    })
  })
}

// ---------------------------------------------------------------------------
// リクエストボディキャプチャ
// ---------------------------------------------------------------------------

/**
 * 共通: リクエスト本文を {@code captured.lastBody} に格納する小道具。
 *
 * <p>Playwright の {@code postDataJSON()} が型 {@code unknown} を返すので、
 * 受け取り側が {@code as} で narrowing する前提で {@code unknown} のまま保持する。</p>
 */
async function captureBody(
  route: Route,
  captured: { lastBody: unknown } | undefined,
): Promise<void> {
  if (!captured) return
  try {
    captured.lastBody = route.request().postDataJSON() as unknown
  } catch {
    captured.lastBody = null
  }
}

// ---------------------------------------------------------------------------
// fixture builder（BE DTO 準拠）
// ---------------------------------------------------------------------------

/** DailyAttendanceResponse（DailyAttendanceRecord）の雛形。 */
export function buildDailyAttendanceRecord(
  overrides: Partial<DailyAttendanceResponse> = {},
): DailyAttendanceResponse {
  return {
    id: 1,
    teamId: DEFAULT_TEAM_ID,
    studentUserId: STUDENT_USER_ID_1,
    attendanceDate: DEFAULT_DATE,
    status: 'UNDECIDED',
    absenceReason: undefined,
    arrivalTime: undefined,
    leaveTime: undefined,
    comment: undefined,
    familyNoticeId: undefined,
    recordedAt: `${DEFAULT_DATE}T09:00:00.000Z`,
    createdAt: `${DEFAULT_DATE}T09:00:00.000Z`,
    updatedAt: `${DEFAULT_DATE}T09:00:00.000Z`,
    ...overrides,
  }
}

/** DailyRollCallSummary の雛形。 */
export function buildDailyRollCallSummary(
  overrides: Partial<DailyRollCallSummary> = {},
): DailyRollCallSummary {
  return {
    date: DEFAULT_DATE,
    teamId: DEFAULT_TEAM_ID,
    total: 3,
    attending: 3,
    partial: 0,
    absent: 0,
    undecided: 0,
    ...overrides,
  }
}

/** CandidateItem の雛形。 */
export function buildCandidateItem(
  overrides: Partial<CandidateItem> = {},
): CandidateItem {
  return {
    studentUserId: STUDENT_USER_ID_1,
    displayName: '山田太郎',
    dailyStatus: 'UNDECIDED',
    previousPeriodStatus: undefined,
    ...overrides,
  }
}

/** PeriodAttendanceSummary の雛形。 */
export function buildPeriodAttendanceSummary(
  overrides: Partial<PeriodAttendanceSummary> = {},
): PeriodAttendanceSummary {
  return {
    date: DEFAULT_DATE,
    teamId: DEFAULT_TEAM_ID,
    periodNumber: 1,
    total: 3,
    attending: 3,
    partial: 0,
    absent: 0,
    undecided: 0,
    ...overrides,
  }
}

/** TransitionAlertResponse の雛形。 */
export function buildTransitionAlertResponse(
  overrides: Partial<TransitionAlertResponse> = {},
): TransitionAlertResponse {
  return {
    id: 1,
    teamId: DEFAULT_TEAM_ID,
    studentUserId: STUDENT_USER_ID_1,
    attendanceDate: DEFAULT_DATE,
    previousPeriodNumber: 2,
    currentPeriodNumber: 3,
    previousPeriodStatus: 'ATTENDING',
    currentPeriodStatus: 'ABSENT',
    alertLevel: 'NORMAL',
    resolved: false,
    resolvedAt: undefined,
    resolvedBy: undefined,
    resolutionNote: undefined,
    createdAt: `${DEFAULT_DATE}T10:00:00.000Z`,
    ...overrides,
  }
}

/** TransitionAlertListResponse の雛形。 */
export function buildTransitionAlertListResponse(
  overrides: Partial<TransitionAlertListResponse> = {},
): TransitionAlertListResponse {
  return {
    teamId: DEFAULT_TEAM_ID,
    attendanceDate: DEFAULT_DATE,
    alerts: [],
    totalCount: 0,
    unresolvedCount: 0,
    ...overrides,
  }
}

/** FamilyAttendanceNoticeResponse の雛形。 */
export function buildFamilyAttendanceNoticeResponse(
  overrides: Partial<FamilyAttendanceNoticeResponse> = {},
): FamilyAttendanceNoticeResponse {
  return {
    id: 1,
    teamId: DEFAULT_TEAM_ID,
    studentUserId: STUDENT_USER_ID_1,
    submitterUserId: GUARDIAN_USER_ID,
    attendanceDate: DEFAULT_DATE,
    noticeType: 'ABSENCE',
    reason: 'SICK',
    reasonDetail: undefined,
    expectedArrivalTime: undefined,
    expectedLeaveTime: undefined,
    attachedDownloadUrls: [],
    status: 'PENDING',
    acknowledgedBy: undefined,
    acknowledgedAt: undefined,
    appliedToRecord: false,
    createdAt: `${DEFAULT_DATE}T08:00:00.000Z`,
    updatedAt: `${DEFAULT_DATE}T08:00:00.000Z`,
    ...overrides,
  }
}

/** FamilyNoticeListResponse の雛形。 */
export function buildFamilyNoticeListResponse(
  overrides: Partial<FamilyNoticeListResponse> = {},
): FamilyNoticeListResponse {
  return {
    teamId: DEFAULT_TEAM_ID,
    attendanceDate: DEFAULT_DATE,
    records: [],
    totalCount: 0,
    unacknowledgedCount: 0,
    ...overrides,
  }
}

/** MonthlyStatisticsResponse の雛形。 */
export function buildMonthlyStatisticsResponse(
  overrides: Partial<MonthlyStatisticsResponse> = {},
): MonthlyStatisticsResponse {
  return {
    year: 2026,
    month: 5,
    teamId: DEFAULT_TEAM_ID,
    totalSchoolDays: 20,
    totalStudents: 30,
    presentCount: 25,
    absentCount: 5,
    undecidedCount: 0,
    attendanceRate: 0.833,
    studentBreakdown: [],
    ...overrides,
  }
}

// ---------------------------------------------------------------------------
// API モック
// ---------------------------------------------------------------------------

/**
 * GET /api/v1/teams/{teamId}/attendance/daily をモック。
 *
 * <p>日次出欠一覧を返す。クエリパラメータ {@code ?date=...} は glob で無視される。</p>
 */
export async function mockGetDailyAttendance(
  page: Page,
  records: DailyAttendanceResponse[],
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/daily/start-candidates**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: {
          items: records.map((record) => ({
            studentUserId: record.studentUserId,
            displayName: record.studentDisplayName ?? `生徒 ${record.studentUserId}`,
            record,
          })),
          total: records.length,
          page: 0,
          size: 50,
        },
      }),
    })
  })
}

/**
 * POST /api/v1/teams/{teamId}/attendance/daily/roll-call をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文が記録される。</p>
 */
export async function mockSubmitDailyRollCall(
  page: Page,
  summary: DailyRollCallSummary,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/daily/roll-call', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue()
      return
    }
    await captureBody(route, captured)
    const wireSummary = {
      attendanceDate: summary.date,
      teamId: summary.teamId,
      totalCount: summary.total,
      presentCount: summary.attending + summary.partial,
      absentCount: summary.absent,
      undecidedCount: summary.undecided,
    }
    await route.fulfill({
      status: 201,
      contentType: 'application/json',
      body: JSON.stringify({ data: wireSummary }),
    })
  })
}

/** GET /api/v1/teams/{teamId}/attendance/periods/{periodNumber}/candidates をモック。 */
export async function mockGetPeriodCandidates(
  page: Page,
  candidates: CandidateItem[],
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/periods/*/start-candidates**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: {
          items: candidates.map((candidate) => ({
            ...candidate,
            record: null,
          })),
          total: candidates.length,
          page: 0,
          size: 50,
        },
      }),
    })
  })
}

/**
 * POST /api/v1/teams/{teamId}/attendance/periods/{periodNumber} をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文が記録される。</p>
 */
export async function mockSubmitPeriodAttendance(
  page: Page,
  summary: PeriodAttendanceSummary,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/periods/*', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue()
      return
    }
    await captureBody(route, captured)
    await route.fulfill({
      status: 201,
      contentType: 'application/json',
      body: JSON.stringify({ data: summary }),
    })
  })
}

/** GET /api/v1/teams/{teamId}/attendance/transition-alerts をモック。 */
export async function mockGetTransitionAlerts(
  page: Page,
  response: TransitionAlertListResponse,
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/transition-alerts**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: response }),
    })
  })
}

/**
 * POST /api/v1/teams/{teamId}/attendance/transition-alerts/{id}/resolve をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文が記録される。</p>
 */
export async function mockResolveTransitionAlert(
  page: Page,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/transition-alerts/*/resolve', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue()
      return
    }
    await captureBody(route, captured)
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: null }),
    })
  })
}

/** GET /api/v1/teams/{teamId}/attendance/notices をモック（担任側：連絡一覧）。 */
export async function mockGetFamilyNotices(
  page: Page,
  response: FamilyNoticeListResponse,
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/notices**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: response }),
    })
  })
}

/**
 * POST /api/v1/me/attendance/notices をモック（保護者側：連絡送信）。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文が記録される。</p>
 */
export async function mockSubmitFamilyNotice(
  page: Page,
  response?: FamilyAttendanceNoticeResponse,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route('**/api/v1/me/attendance/notices', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue()
      return
    }
    await captureBody(route, captured)
    await route.fulfill({
      status: 201,
      contentType: 'application/json',
      body: JSON.stringify({ data: response ?? buildFamilyAttendanceNoticeResponse() }),
    })
  })
}

/**
 * POST /api/v1/teams/{teamId}/attendance/notices/{id}/acknowledge をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文が記録される。</p>
 */
export async function mockAcknowledgeFamilyNotice(
  page: Page,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/notices/*/acknowledge', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue()
      return
    }
    await captureBody(route, captured)
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: buildFamilyAttendanceNoticeResponse({ status: 'ACKNOWLEDGED' }),
      }),
    })
  })
}

/**
 * POST /api/v1/teams/{teamId}/attendance/notices/{id}/apply をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文が記録される。</p>
 */
export async function mockApplyFamilyNotice(
  page: Page,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/notices/*/apply', async (route) => {
    if (route.request().method() !== 'POST') {
      await route.continue()
      return
    }
    await captureBody(route, captured)
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: buildFamilyAttendanceNoticeResponse({ status: 'APPLIED', appliedToRecord: true }),
      }),
    })
  })
}

/** GET /api/v1/teams/{teamId}/attendance/statistics/monthly をモック。 */
export async function mockGetMonthlyStatistics(
  page: Page,
  response: MonthlyStatisticsResponse | null,
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/statistics/monthly**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: response ? 200 : 404,
      contentType: 'application/json',
      body: JSON.stringify(response ? { data: response } : { error: 'Not Found' }),
    })
  })
}

/** GET /api/v1/teams/{teamId}/attendance/statistics/term をモック。 */
export async function mockGetTermStatistics(
  page: Page,
  response: unknown,
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/statistics/term**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: response }),
    })
  })
}

// ---------------------------------------------------------------------------
// F03.13 Phase 16: 開示判断フロー + 生徒・保護者インボックス
// ---------------------------------------------------------------------------

/** AtRiskStudentResponse の雛形（WARNING 状態の生徒）。 */
export function buildAtRiskStudentResponse(
  overrides: Partial<AtRiskStudentResponse> = {},
): AtRiskStudentResponse {
  return {
    studentUserId: STUDENT_USER_ID_1,
    status: 'WARNING' as EvaluationStatus,
    requirementRuleId: 10,
    currentAttendanceRate: 0.82,
    remainingAllowedAbsences: 5,
    evaluatedAt: '2026-05-01T10:00:00.000Z',
    ...overrides,
  }
}

/** AttendanceRequirementEvaluation の雛形（開示判断で使用する evaluationId 取得用）。 */
export function buildAttendanceRequirementEvaluation(
  overrides: Partial<AttendanceRequirementEvaluation> = {},
): AttendanceRequirementEvaluation {
  return {
    id: 999,
    requirementRuleId: 10,
    studentUserId: STUDENT_USER_ID_1,
    summaryId: 1,
    status: 'RISK' as EvaluationStatus,
    currentAttendanceRate: 0.82,
    remainingAllowedAbsences: 5,
    evaluatedAt: '2026-05-01T10:00:00.000Z',
    ...overrides,
  }
}

/** DisclosedEvaluationResponse の雛形（生徒・保護者向けインボックス用）。 */
export function buildDisclosedEvaluationResponse(
  overrides: Partial<DisclosedEvaluationResponse> = {},
): DisclosedEvaluationResponse {
  return {
    evaluationId: 999,
    ruleId: 10,
    ruleName: '進級要件（2026年度）',
    status: 'RISK' as EvaluationStatus,
    mode: 'WITH_NUMBERS',
    message: undefined,
    disclosedAt: '2026-05-01T10:00:00.000Z',
    currentRate: 0.82,
    remainingAllowedDays: 5,
    ...overrides,
  }
}

/** DisclosureResponse の雛形（開示/非開示 POST レスポンス用）。 */
export function buildDisclosureResponse(
  overrides: Partial<DisclosureResponse> = {},
): DisclosureResponse {
  return {
    id: 1,
    evaluationId: 999,
    studentUserId: STUDENT_USER_ID_1,
    decision: 'DISCLOSED',
    mode: 'WITH_NUMBERS',
    recipients: 'BOTH',
    message: undefined,
    decidedBy: TEACHER_USER_ID,
    decidedAt: '2026-05-01T10:00:00.000Z',
    ...overrides,
  }
}

/**
 * GET /api/v1/teams/{teamId}/attendance/requirements/at-risk をモック。
 *
 * <p>クエリパラメータ（status=...）の有無に関わらず glob でマッチさせる。</p>
 */
export async function mockGetAtRiskStudents(
  page: Page,
  students: AtRiskStudentResponse[],
): Promise<void> {
  await page.route('**/api/v1/teams/*/attendance/requirements/at-risk**', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: students }),
    })
  })
}

/**
 * GET /api/v1/students/{studentId}/attendance/requirements/evaluations をモック。
 *
 * <p>requirements.vue の onDisclose() 内部で studentUserId を使って evaluationId を取得するため必要。</p>
 */
export async function mockGetStudentEvaluations(
  page: Page,
  evaluations: AttendanceRequirementEvaluation[],
): Promise<void> {
  await page.route(
    '**/api/v1/students/*/attendance/requirements/evaluations',
    async (route) => {
      if (route.request().method() !== 'GET') {
        await route.continue()
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ data: evaluations }),
      })
    },
  )
}

/**
 * POST /api/v1/teams/{teamId}/attendance/requirements/evaluations/{evaluationId}/disclose をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文（mode/recipients/message）が記録される。</p>
 */
export async function mockDisclose(
  page: Page,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route(
    '**/api/v1/teams/*/attendance/requirements/evaluations/*/disclose',
    async (route) => {
      if (route.request().method() !== 'POST') {
        await route.continue()
        return
      }
      await captureBody(route, captured)
      await route.fulfill({
        status: 201,
        contentType: 'application/json',
        body: JSON.stringify({ data: buildDisclosureResponse() }),
      })
    },
  )
}

/**
 * POST /api/v1/teams/{teamId}/attendance/requirements/evaluations/{evaluationId}/withhold をモック。
 *
 * <p>{@code captured} を渡すと {@code lastBody} にリクエスト本文（withholdReason）が記録される。</p>
 */
export async function mockWithhold(
  page: Page,
  captured?: { lastBody: unknown },
): Promise<void> {
  await page.route(
    '**/api/v1/teams/*/attendance/requirements/evaluations/*/withhold',
    async (route) => {
      if (route.request().method() !== 'POST') {
        await route.continue()
        return
      }
      await captureBody(route, captured)
      await route.fulfill({
        status: 201,
        contentType: 'application/json',
        body: JSON.stringify({
          data: buildDisclosureResponse({ decision: 'WITHHELD', mode: undefined }),
        }),
      })
    },
  )
}

/**
 * GET /api/v1/me/attendance/requirements/disclosed をモック。
 *
 * <p>生徒・保護者向けのインボックス一覧を返す。</p>
 */
export async function mockGetMyDisclosedEvaluations(
  page: Page,
  evaluations: DisclosedEvaluationResponse[],
): Promise<void> {
  await page.route('**/api/v1/me/attendance/requirements/disclosed', async (route) => {
    if (route.request().method() !== 'GET') {
      await route.continue()
      return
    }
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: evaluations }),
    })
  })
}
