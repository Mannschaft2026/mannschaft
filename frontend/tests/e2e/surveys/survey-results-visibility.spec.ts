import { test, expect, type Page } from '@playwright/test'
import {
  setupAuth,
  mockSurveyApi,
  buildSurvey,
  buildQuestion,
  buildSurveyDetail,
  buildResultSummary,
  waitForSurveyDetail,
  gotoSurveyDetail,
} from './_helpers'

/**
 * F05.4 アンケート画面 E2E — SURVEY-005 結果可視性 (resultsVisibility)
 *
 * <p>3 シナリオ:</p>
 * <ul>
 *   <li>SURVEY-005a: {@code resultsVisibility = 'CREATOR_ONLY'}
 *       — 作成者・ADMIN+ のみ結果見える、それ以外は不可</li>
 *   <li>SURVEY-005b: {@code resultsVisibility = 'RESPONDENTS'}
 *       — 回答済み MEMBER は見える、未回答 MEMBER は見えない</li>
 *   <li>SURVEY-005c: {@code resultsVisibility = 'ALL_MEMBERS'}
 *       — 全員結果見える（未回答 MEMBER でも結果画面に直接遷移）</li>
 * </ul>
 *
 * <h2>現状実装 ({@code pages/surveys/[surveyId].vue}) の判定ロジック</h2>
 *
 * <p>設計書 docs/features/F05.4_survey_vote.md L1377〜「結果閲覧権限の判定」に準拠。</p>
 *
 * <pre>
 * canViewResults:
 *   - isCreator (createdBy.id === currentUser.id) → true
 *   - isAdminPlus (RoleAccess の roleName が ADMIN/SYSTEM_ADMIN) → true
 *   - resultsVisibility:
 *     - CREATOR_ONLY  → false
 *     - RESPONDENTS   → hasResponded === true で true
 *     - ALL_MEMBERS   → true
 *     - AFTER_CLOSE   → status === 'CLOSED' で true
 *
 * displayMode:
 *   1) status === 'DRAFT'              → 'draft'
 *   2) resultsWithheldReason（匿名。BE の判定）
 *        → 受付中かつ未回答は 'response'、それ以外は 'results-withheld-privacy'
 *   3) canViewResults                  → 'results'
 *   4) status === 'PUBLISHED'          → 'response'
 *   5) status === 'CLOSED' & 権限なし  → 'closed-no-permission'
 * </pre>
 *
 * <p>結果閲覧権限を回答画面より優先するため、ALL_MEMBERS では未回答 MEMBER も
 * 直接 'results' に遷移する。CREATOR_ONLY / RESPONDENTS で結果権限を持たない
 * 未回答ユーザーは従来通り 'response' に誘導される。</p>
 */

const TEAM_ID = 1
const SURVEY_ID = 501

const CREATOR_ID = 100
const ADMIN_ID = 200
const MEMBER_ID = 300

/** 匿名アンケートの結果を伏せる理由の文言（ja）。 */
const BEFORE_CLOSE_TEXT = '匿名を守るため、結果は締切後に、回答が5人以上のときだけ表示します'
const FEW_RESPONDENTS_TEXT = '回答が5人未満のため、匿名を守るために結果を表示しません'

// ---------------------------------------------------------------------------
// 共通モックデータ
// ---------------------------------------------------------------------------

const QUESTION = buildQuestion({
  id: 1,
  questionText: 'お気に入りの曜日は？',
  questionType: 'SINGLE_CHOICE',
  isRequired: true,
  sortOrder: 1,
  options: [
    { id: 11, optionText: '月曜', sortOrder: 1 },
    { id: 12, optionText: '火曜', sortOrder: 2 },
  ],
})

const RESULT_SUMMARY = buildResultSummary({
  questionId: 1,
  questionText: 'お気に入りの曜日は？',
  questionType: 'SINGLE_CHOICE',
  totalResponses: 3,
  optionResults: [
    { optionId: 11, optionText: '月曜', count: 2, percentage: 66.7 },
    { optionId: 12, optionText: '火曜', count: 1, percentage: 33.3 },
  ],
})

/** RoleAccess の me/permissions モック (roleName を切替可能) */
async function mockMePermissions(
  page: Page,
  roleName: 'SYSTEM_ADMIN' | 'ADMIN' | 'MEMBER',
): Promise<void> {
  await page.route(`**/api/v1/teams/${TEAM_ID}/me/permissions`, async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        data: {
          roleName,
          permissions: [],
        },
      }),
    })
  })
}

/** 詳細ページ周辺の「叩かれうるが本テストで関係しない」API を空応答で潰す。 */
async function mockSideApis(page: Page): Promise<void> {
  // getSurvey は実 BE wire 形（行配列）の /api/v1/surveys/{id}/responses/me を叩き、
  // 行の有無から hasResponded を導出する（useSurveyApi.adaptMyResponse / getSurvey）。
  // 既定は「未回答」= 空配列の wire 形で返す。回答済みを期待するテスト
  // （RESPONDENTS × 非作成者・非管理者）は、本ヘルパー呼び出し後に同 path を
  // 非空 wire 配列で上書きすること（Playwright は後着優先）。
  await page.route('**/api/v1/surveys/*/responses/me', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ data: [] }),
    })
  })
}

/**
 * 「自分は回答済み」を表す wire 行（`responses/me` が返す行配列の1件）。
 *
 * ⚠️ これは `mockSurveyApi` の `myResponseById` に渡すこと。
 * かつては同 path を spec 側の `page.route` で先に上書きする専用ヘルパーがあったが、
 * その後に呼ぶ `mockSurveyApi` が同じ path を登録し直すため、**Playwright の後着優先で
 * 常に上書きされて無効化**されていた（＝「回答済み」を作ったつもりが未回答のままだった）。
 * `myResponseById` は `mockSurveyApi` の内部で登録されるので後から潰されない。
 */
function respondedSelfRow(viewerId: number) {
  return {
    id: 1,
    surveyId: SURVEY_ID,
    questionId: QUESTION.id,
    userId: viewerId,
    optionId: null,
    textResponse: 'x',
    createdAt: '2026-04-20T00:00:00Z',
  }
}

// ---------------------------------------------------------------------------
// SURVEY-005a: CREATOR_ONLY
// ---------------------------------------------------------------------------

test.describe('SURVEY-005a: 結果可視性 CREATOR_ONLY', () => {
  test.beforeEach(async ({ page }) => {
    await mockSideApis(page)
  })

  test('作成者本人 (MEMBER ロール) は結果が見える', async ({ page }) => {
    await setupAuth(page, {
      userId: CREATOR_ID,
      displayName: 'creator-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'CREATOR_ONLY',
      allowMultipleSubmissions: false,
      hasResponded: true, // PUBLISHED + 結果表示には回答済み (or CLOSED) が必須
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-mode-closed-no-permission"]')).toHaveCount(0)
  })

  test('ADMIN ロール (作成者でない) は結果が見える', async ({ page }) => {
    await setupAuth(page, {
      userId: ADMIN_ID,
      displayName: 'admin-user',
      role: 'ADMIN',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'ADMIN')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'CREATOR_ONLY',
      allowMultipleSubmissions: false,
      hasResponded: true,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: {
        // BE は ADMIN に viewerCanManage = true を返す（画面はロール名でなくこの値に従う。CMP-041）
        [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true, {
          canManage: true,
          canViewTeamBreakdown: true,
        }),
      },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
  })

  test('一般 MEMBER (未回答) は回答画面のみ — 結果は見えない', async ({ page }) => {
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'CREATOR_ONLY',
      allowMultipleSubmissions: false,
      hasResponded: false, // 未回答
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-response"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-results"]')).toHaveCount(0)
  })

  test('一般 MEMBER (回答済み・複数回答不可・PUBLISHED) は回答画面にフォールバック', async ({
    page,
  }) => {
    // 現状実装: PUBLISHED + hasResponded + !allowMultipleSubmissions
    //   → canViewResults=false ゆえ displayMode='response'。
    //   SurveyResponseForm 側で「既に回答済み」表示が出る想定。
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'CREATOR_ONLY',
      allowMultipleSubmissions: false,
      hasResponded: true,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-response"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-results"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-mode-closed-no-permission"]')).toHaveCount(0)
  })

  test('一般 MEMBER (回答済み・CLOSED) は結果非公開メッセージが表示される', async ({ page }) => {
    // CLOSED + canViewResults=false → 'closed-no-permission'
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'CLOSED',
      resultsVisibility: 'CREATOR_ONLY',
      allowMultipleSubmissions: false,
      hasResponded: true,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-closed-no-permission"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-results"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
  })
})

// ---------------------------------------------------------------------------
// SURVEY-005b: RESPONDENTS
// ---------------------------------------------------------------------------

test.describe('SURVEY-005b: 結果可視性 RESPONDENTS', () => {
  test.beforeEach(async ({ page }) => {
    await mockSideApis(page)
  })

  test('MEMBER (回答済み・複数回答不可) は結果が見える', async ({ page }) => {
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'RESPONDENTS',
      allowMultipleSubmissions: false,
      hasResponded: true,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
      // RESPONDENTS 可視性で非作成者・非管理者が結果を見るには hasResponded=true が必須。
      // getSurvey は responses/me の行有無から導出するため、非空の行配列を渡す。
      myResponseById: { [SURVEY_ID]: [respondedSelfRow(MEMBER_ID)] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
  })

  test('MEMBER (未回答) は回答画面 — 結果は見えない', async ({ page }) => {
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'RESPONDENTS',
      allowMultipleSubmissions: false,
      hasResponded: false,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-response"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-results"]')).toHaveCount(0)
  })
})

// ---------------------------------------------------------------------------
// SURVEY-005c: ALL_MEMBERS
// ---------------------------------------------------------------------------

test.describe('SURVEY-005c: 結果可視性 ALL_MEMBERS', () => {
  test.beforeEach(async ({ page }) => {
    await mockSideApis(page)
  })

  test('MEMBER (未回答・PUBLISHED) は ALL_MEMBERS なので結果画面に直接遷移', async ({ page }) => {
    // 設計書 docs/features/F05.4_survey_vote.md L1377〜:
    //   resultsVisibility = ALWAYS (実装は ALL_MEMBERS) は誰でも閲覧可。
    //   結果閲覧権限が回答可否より優先されるため、未回答 MEMBER でも 'results'。
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'ALL_MEMBERS',
      allowMultipleSubmissions: false,
      hasResponded: false,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
  })

  test('MEMBER (回答済み・複数回答不可) は結果が見える', async ({ page }) => {
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'ALL_MEMBERS',
      allowMultipleSubmissions: false,
      hasResponded: true,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
  })

  test('MEMBER (未回答・CLOSED) は ALL_MEMBERS なので結果が見える', async ({ page }) => {
    // CLOSED + canViewResults=true (ALL_MEMBERS) → 'results'
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')

    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'CLOSED',
      resultsVisibility: 'ALL_MEMBERS',
      allowMultipleSubmissions: false,
      hasResponded: false,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-mode-closed-no-permission"]')).toHaveCount(0)
  })
})

// ---------------------------------------------------------------------------
// SURVEY-005d: 匿名アンケートの結果を伏せる（CMP-261231-0026）と回答導線
//
// 匿名アンケートの結果は「締切後 かつ 回答者5人以上」のときだけ、作成者・管理者も含めて見せる。
// 判定は BE が行い、詳細応答の resultsWithheldReason で理由を返す。FE は理由を表示し、
// 回答数や公開設定からは独自に判定しない。記名アンケートの表示は変わらない。
// ---------------------------------------------------------------------------
test.describe('SURVEY-005d: 匿名アンケートの結果を伏せる理由と回答導線', () => {
  test.beforeEach(async ({ page }) => {
    await mockSideApis(page)
  })

  /** 「自分の回答」1 行（これが返ると詳細画面の hasResponded が true になる）。 */
  const MY_RESPONSE_ROW = {
    id: 9001,
    surveyId: SURVEY_ID,
    questionId: 1,
    userId: MEMBER_ID,
    optionId: 1,
    textResponse: null,
  }

  /**
   * ALL_MEMBERS で受付中のアンケートを、匿名・記名と回答者数を変えて組み立てる。
   *
   * 「自分が回答済みか」はここでは指定しない。詳細画面の hasResponded は
   * 「自分の回答」API から導出されるため、mockSurveyApi の myResponseById で与える。
   */
  function buildOpenSurvey(responseCount: number, isAnonymous: boolean) {
    return buildSurvey({
      id: SURVEY_ID,
      status: 'PUBLISHED',
      resultsVisibility: 'ALL_MEMBERS',
      isAnonymous,
      responseCount,
      allowMultipleSubmissions: false,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
  }

  async function loginAsMember(page: Parameters<typeof mockSideApis>[0]) {
    await setupAuth(page, {
      userId: MEMBER_ID,
      displayName: 'member-user',
      role: 'MEMBER',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'MEMBER')
  }

  /** 結果を伏せる匿名アンケート。BE は詳細応答で理由を返し、viewerCanViewResults を false にする。 */
  function withheldDetail(
    survey: ReturnType<typeof buildSurvey>,
    reason: 'BEFORE_CLOSE' | 'FEW_RESPONDENTS',
    canManage = false,
  ) {
    return buildSurveyDetail(
      survey,
      [QUESTION],
      false,
      { canManage, canViewTeamBreakdown: false },
      reason,
    )
  }

  test('匿名 + 受付中 + 未回答 → 回答フォームが先に出て、結果の扱いは添え書きになる', async ({
    page,
  }) => {
    await loginAsMember(page)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: withheldDetail(buildOpenSurvey(0, true), 'BEFORE_CLOSE') },
      resultsForbiddenIds: [SURVEY_ID],
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-response"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-results-withheld-notice"]')).toHaveText(
      BEFORE_CLOSE_TEXT,
    )
    await expect(
      page.locator('[data-testid="survey-mode-results-withheld-privacy"]'),
    ).toHaveCount(0)
  })

  test('匿名 + 受付中 + 回答者20名 + 回答済み → 人数によらず伏せ、表示する条件を示す', async ({
    page,
  }) => {
    await loginAsMember(page)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: withheldDetail(buildOpenSurvey(20, true), 'BEFORE_CLOSE') },
      resultsForbiddenIds: [SURVEY_ID],
      // hasResponded は「自分の回答」API から導出されるため、ここで回答済みにする
      myResponseById: { [SURVEY_ID]: [MY_RESPONSE_ROW] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(
      page.locator('[data-testid="survey-mode-results-withheld-privacy"]'),
    ).toHaveText(BEFORE_CLOSE_TEXT)
    await expect(page.locator('[data-testid="survey-results-panel"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-mode-results-forbidden"]')).toHaveCount(0)
  })

  test('匿名 + 締切後 + 回答者4名 → 作成者（管理操作可）にも伏せ、5人未満の理由だけを示す', async ({
    page,
  }) => {
    await setupAuth(page, {
      userId: CREATOR_ID,
      displayName: 'creator-user',
      role: 'ADMIN',
      scopeType: 'TEAM',
      scopeId: TEAM_ID,
    })
    await mockMePermissions(page, 'ADMIN')
    const survey = { ...buildOpenSurvey(4, true), status: 'CLOSED' as const }
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: withheldDetail(survey, 'FEW_RESPONDENTS', true) },
      resultsForbiddenIds: [SURVEY_ID],
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    // 完全一致で固定する（「あと何人」などの期待を持たせる文言を足さない）
    await expect(
      page.locator('[data-testid="survey-mode-results-withheld-privacy"]'),
    ).toHaveText(FEW_RESPONDENTS_TEXT)
    await expect(page.locator('[data-testid="survey-results-panel"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toHaveCount(0)
  })

  test('匿名 + 受付中の状態のまま期限切れ + 5人未満 + 未回答 → 回答フォームも回答導線も出さず理由を示す', async ({
    page,
  }) => {
    await loginAsMember(page)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: withheldDetail(buildOpenSurvey(4, true), 'FEW_RESPONDENTS') },
      resultsForbiddenIds: [SURVEY_ID],
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(
      page.locator('[data-testid="survey-mode-results-withheld-privacy"]'),
    ).toHaveText(FEW_RESPONDENTS_TEXT)
    await expect(page.locator('[data-testid="survey-mode-response"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toHaveCount(0)
  })

  test('匿名 + 締切後 + 伏せる理由なし → 結果を表示する', async ({ page }) => {
    await loginAsMember(page)
    const survey = { ...buildOpenSurvey(5, true), status: 'CLOSED' as const }
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(
      page.locator('[data-testid="survey-mode-results-withheld-privacy"]'),
    ).toHaveCount(0)
  })

  test('非匿名 + ALL_MEMBERS + 回答者1名 → 結果を表示する（巻き添えで塞いでいない）', async ({
    page,
  }) => {
    await loginAsMember(page)
    const survey = buildOpenSurvey(1, false)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(
      page.locator('[data-testid="survey-mode-results-withheld-privacy"]'),
    ).toHaveCount(0)
  })

  test('非匿名 + ALL_MEMBERS + PUBLISHED + 未回答 → 結果画面に回答導線がある（詰みの再発防止）', async ({
    page,
  }) => {
    // 非匿名の ALWAYS は公開直後から全員が結果画面へ落ちる。ここに回答導線が無いと
    // 未回答者が結果画面に固定され、UI から回答を一件も集められない。
    await loginAsMember(page)
    const survey = buildOpenSurvey(3, false)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    const cta = page.locator('[data-testid="survey-respond-cta"]')
    await expect(cta).toBeVisible()

    // 押すと回答フォームへ移れること（導線が実際に機能する）
    await cta.click()
    await expect(page.locator('[data-testid="survey-mode-response"]')).toBeVisible()
  })

  test('回答済み + 複数回答不可 → 結果画面に回答導線は出ない', async ({ page }) => {
    await loginAsMember(page)
    const survey = buildOpenSurvey(6, false)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
      myResponseById: { [SURVEY_ID]: [MY_RESPONSE_ROW] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toHaveCount(0)
  })

  test('CLOSED では結果画面に回答導線が出ない（境界）', async ({ page }) => {
    await loginAsMember(page)
    const survey = buildSurvey({
      id: SURVEY_ID,
      status: 'CLOSED',
      resultsVisibility: 'ALL_MEMBERS',
      isAnonymous: false,
      responseCount: 3,
      allowMultipleSubmissions: false,
      createdBy: { id: CREATOR_ID, displayName: 'creator-user' },
    })
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toHaveCount(0)
  })

  test('配信対象外（結果 API が 403）→ 結果パネルも回答導線も出さず理由を示す', async ({
    page,
  }) => {
    // TARGETED の名簿外 / includeSupporters=false で除外された SUPPORTER のケース。
    // FE の楽観判定で結果パネルと CTA を出すと「押せるのに必ず失敗する」導線になる。
    await loginAsMember(page)
    const survey = buildOpenSurvey(3, false)
    await mockSurveyApi(page, {
      // 配信対象外: BE は詳細応答でも false を返す（結果 API の 403 と同じ判定点）
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], false) },
      resultsForbiddenIds: [SURVEY_ID],
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    const forbidden = page.locator('[data-testid="survey-mode-results-forbidden"]')
    await expect(forbidden).toBeVisible()
    // 集計も回答導線も出さない
    await expect(page.locator('[data-testid="survey-results-panel"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-mode-results"]')).toHaveCount(0)
  })

  test('配信対象なら従来どおり結果と回答導線が出る（陽性対照）', async ({ page }) => {
    // 過剰に塞いでいないことの裏取り。403 を返さなければ従来どおり。
    await loginAsMember(page)
    const survey = buildOpenSurvey(3, false)
    await mockSurveyApi(page, {
      detailById: { [SURVEY_ID]: buildSurveyDetail(survey, [QUESTION], true) },
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    await expect(page.locator('[data-testid="survey-mode-results"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toBeVisible()
    await expect(
      page.locator('[data-testid="survey-mode-results-forbidden"]'),
    ).toHaveCount(0)
  })

  test('viewerCanViewResults が欠けた応答は fail-closed（結果も回答導線も出さない）', async ({
    page,
  }) => {
    // 旧 BE・キャッシュされた古い応答・項目を落としたモックなど、フラグが無い応答のケース。
    //
    // Issue #2779 で 403 プローブを撤去した。プローブが在った頃は「実際に叩いて 403 か見る」
    // という裏付けがあったので、フラグが無くても許可へ倒して問題なかった。撤去した今は
    // 判断材料が一つも無いため、許可へ倒すと配信対象外の利用者に結果と回答導線が出てしまう。
    // よってフラグ欠落は不可視に倒す（このリポジトリの可視性は fail-closed が原則）。
    await loginAsMember(page)
    const survey = buildOpenSurvey(3, false)
    const detail = buildSurveyDetail(survey, [QUESTION], true)
    // BE が項目を返さない応答を再現する（型上は必須だがワイヤ上は欠落しうる）。
    const detailWithoutFlag = {
      data: { ...detail.data, viewerCanViewResults: undefined as unknown as boolean },
    }
    await mockSurveyApi(page, {
      resultsById: { [SURVEY_ID]: [RESULT_SUMMARY] },
    })
    await page.route('**/api/v1/teams/*/surveys/*', async (route) => {
      if (route.request().method() !== 'GET') {
        await route.continue()
        return
      }
      await route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(detailWithoutFlag),
      })
    })

    await gotoSurveyDetail(page, SURVEY_ID, 'team', TEAM_ID)
    await waitForSurveyDetail(page, SURVEY_ID)

    // 見せないだけでよい（エラー扱い・再試行導線にはしない）
    await expect(page.locator('[data-testid="survey-mode-results-forbidden"]')).toBeVisible()
    await expect(page.locator('[data-testid="survey-results-panel"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-respond-cta"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="survey-mode-results"]')).toHaveCount(0)
  })
})
