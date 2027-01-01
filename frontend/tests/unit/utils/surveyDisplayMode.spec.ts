// @vitest-environment happy-dom
//
// 検査対象は純関数だけで、Nuxt ランタイム（app context）を必要としない。
// 既定の environment: 'nuxt' は beforeAll で setupNuxt() を走らせるため遅く、
// 負荷が高いと 120 秒の hook timeout でファイルごと落ちる（テスト内容とは無関係の偽赤）。
// ただし setup ファイル経由で読み込まれるモジュールが document を触るので、
// 素の node ではなく DOM のある happy-dom を使う（requestBodySchemaConformance.spec.ts と同方針）。
import { describe, it, expect } from 'vitest'
import {
  resolveSurveyDisplayMode,
  shouldShowRespondCta,
  type SurveyDisplayModeInput,
  type RespondCtaInput,
} from '~/utils/surveyDisplayMode'

/**
 * アンケート詳細画面の表示モード決定（分岐の優先順位）。
 *
 * 本丸は「結果を伏せることが回答導線を食い潰さないこと」。
 * 匿名アンケートの結果は受付中は必ず伏せられる（BE の `resultsWithheldReason`。CMP-261231-0026）。
 * 伏せる画面を `response` より先に判定すると、未回答者が回答フォームへ到達できなくなる。
 */
describe('resolveSurveyDisplayMode（表示モードの優先順位）', () => {
  function mode(overrides: Partial<SurveyDisplayModeInput> = {}) {
    return resolveSurveyDisplayMode({
      status: 'PUBLISHED',
      canViewResults: false,
      resultsWithheldReason: null,
      hasResponded: false,
      allowMultipleSubmissions: false,
      responseRequested: false,
      resultsForbidden: false,
      concealedFromSupportAccess: false,
      ...overrides,
    })
  }

  it('サポート閲覧中に伏せるときは、下書き以外は回答・締切・権限によらず同じ表示にする', () => {
    for (const status of ['PUBLISHED', 'CLOSED'] as const)
      for (const hasResponded of [true, false])
        for (const canViewResults of [true, false])
          expect(mode({ concealedFromSupportAccess: true, status, hasResponded, canViewResults })).toBe('concealed-from-support-access')
    expect(mode({ concealedFromSupportAccess: true, status: 'DRAFT' })).toBe('draft')
  })

  // === 匿名アンケートの結果を伏せる（CMP-261231-0026）===

  it('締切前に伏せるとき、未回答者は結果の閲覧権限によらず回答フォームに到達できる', () => {
    for (const canViewResults of [true, false])
      expect(
        mode({ resultsWithheldReason: 'BEFORE_CLOSE', resultsForbidden: true, canViewResults }),
      ).toBe('response')
  })

  it('締切前に伏せるとき、回答済みなら理由を示す（「権限がない」とは示さない）', () => {
    for (const canViewResults of [true, false])
      expect(
        mode({
          resultsWithheldReason: 'BEFORE_CLOSE',
          resultsForbidden: true,
          canViewResults,
          hasResponded: true,
        }),
      ).toBe('results-withheld-privacy')
  })

  it('伏せた説明の画面からも、回答を修正できるなら回答フォームへ移れる', () => {
    const answered = {
      resultsWithheldReason: 'BEFORE_CLOSE',
      resultsForbidden: true,
      canViewResults: true,
      hasResponded: true,
      responseRequested: true,
    } as const
    expect(mode({ ...answered, allowMultipleSubmissions: true })).toBe('response')
    expect(mode({ ...answered, allowMultipleSubmissions: false })).toBe('results-withheld-privacy')
  })

  it('締切後に伏せるときは、回答の有無・閲覧権限によらず理由を示す', () => {
    for (const hasResponded of [true, false])
      for (const canViewResults of [true, false])
        expect(
          mode({
            status: 'CLOSED',
            resultsWithheldReason: 'FEW_RESPONDENTS',
            resultsForbidden: true,
            hasResponded,
            canViewResults,
          }),
        ).toBe('results-withheld-privacy')
  })

  it('受付中の状態のまま期限を過ぎて5人未満のとき、回答の有無・回答要求によらず理由を示す', () => {
    // BE は期限を過ぎた回答を 409 で断るため、回答フォームを出してはならない
    for (const hasResponded of [true, false])
      for (const responseRequested of [true, false])
        for (const allowMultipleSubmissions of [true, false])
          expect(
            mode({
              status: 'PUBLISHED',
              resultsWithheldReason: 'FEW_RESPONDENTS',
              resultsForbidden: true,
              hasResponded,
              responseRequested,
              allowMultipleSubmissions,
            }),
          ).toBe('results-withheld-privacy')
  })

  it('サポート閲覧中に伏せる表示は、結果を伏せた理由より優先する', () => {
    expect(
      mode({
        concealedFromSupportAccess: true,
        resultsWithheldReason: 'BEFORE_CLOSE',
        hasResponded: true,
      }),
    ).toBe('concealed-from-support-access')
  })

  // === 既存の分岐が壊れていないこと ===

  it('DRAFT は常に draft', () => {
    expect(mode({ status: 'DRAFT', canViewResults: true })).toBe('draft')
    expect(mode({ status: 'DRAFT', canViewResults: false })).toBe('draft')
    // 伏せる条件が立っていても DRAFT が優先される
    expect(mode({ status: 'DRAFT', canViewResults: true, resultsWithheldReason: 'BEFORE_CLOSE' })).toBe(
      'draft',
    )
  })

  it('結果閲覧権限があり伏せる条件が無ければ results', () => {
    expect(mode({ canViewResults: true })).toBe('results')
  })

  it('結果閲覧権限が無ければ PUBLISHED は response・CLOSED は closed-no-permission', () => {
    expect(mode({ canViewResults: false, status: 'PUBLISHED' })).toBe('response')
    expect(mode({ canViewResults: false, status: 'CLOSED' })).toBe('closed-no-permission')
  })

  // === 結果画面から回答フォームへ移れること ===

  it('結果画面で回答導線が押されたら回答フォームへ移る', () => {
    expect(
      mode({
        canViewResults: true,
        status: 'PUBLISHED',
        hasResponded: false,
        responseRequested: true,
      }),
    ).toBe('response')
  })

  it('導線を出せない状態（CLOSED）では回答要求が効かない', () => {
    expect(
      mode({
        canViewResults: true,
        status: 'CLOSED',
        hasResponded: false,
        responseRequested: true,
      }),
    ).toBe('results')
  })

  // === 配信対象外（サーバーが 403 を返す）===

  it('配信対象外（伏せた理由なしの拒否）→ 権限が無い旨を示す', () => {
    // BE は ALWAYS の閲覧範囲を配信母集団に限定している。TARGETED の名簿外や
    // includeSupporters=false で除外された SUPPORTER に結果パネルや回答導線を出すと、
    // 「押せるのに必ず失敗する」導線になる。
    expect(
      mode({
        canViewResults: true,
        status: 'PUBLISHED',
        hasResponded: false,
        resultsForbidden: true,
      }),
    ).toBe('results-forbidden')
  })

  it('配信対象なら従来どおり結果が出る（陽性対照・過剰に塞いでいない）', () => {
    expect(
      mode({
        canViewResults: true,
        status: 'PUBLISHED',
        hasResponded: false,
        resultsForbidden: false,
      }),
    ).toBe('results')
  })

  it('配信対象外では回答要求（CTA 押下）も効かない', () => {
    expect(
      mode({
        canViewResults: true,
        status: 'PUBLISHED',
        hasResponded: false,
        responseRequested: true,
        resultsForbidden: true,
      }),
    ).toBe('results-forbidden')
  })

  it('結果閲覧権限が無いユーザーには results-forbidden を出さない（回答は従来どおり）', () => {
    // canViewResults=false の経路はサーバー判定を仰いでいないため巻き添えにしない
    expect(mode({ canViewResults: false, status: 'PUBLISHED', resultsForbidden: true })).toBe(
      'response',
    )
  })

  it('回答済み＋複数回答不可では回答要求が効かない', () => {
    expect(
      mode({
        canViewResults: true,
        status: 'PUBLISHED',
        hasResponded: true,
        allowMultipleSubmissions: false,
        responseRequested: true,
      }),
    ).toBe('results')
  })
})

/**
 * 結果画面の回答導線（CTA）の出し分け。
 *
 * `ALL_MEMBERS`（BE の `ALWAYS`）は未回答者も結果画面に直接来る仕様のため、
 * ここに導線が無いと**未回答者が結果画面に固定され、UI から回答を集めきれない**。
 * 記名なら公開直後から詰む。
 */
describe('shouldShowRespondCta（結果画面の回答導線）', () => {
  function cta(overrides: Partial<RespondCtaInput> = {}) {
    return shouldShowRespondCta({
      status: 'PUBLISHED',
      hasResponded: false,
      allowMultipleSubmissions: false,
      resultsWithheldReason: null,
      ...overrides,
    })
  }

  it('5人未満で伏せるとき（必ず締切後）は、受付中の状態のままでも回答導線を出さない', () => {
    expect(cta({ resultsWithheldReason: 'FEW_RESPONDENTS' })).toBe(false)
    expect(
      cta({
        resultsWithheldReason: 'FEW_RESPONDENTS',
        hasResponded: true,
        allowMultipleSubmissions: true,
      }),
    ).toBe(false)
    expect(cta({ resultsWithheldReason: 'BEFORE_CLOSE' })).toBe(true)
  })

  it('非匿名＋ALL_MEMBERS＋PUBLISHED＋未回答 → 回答導線が出る（今回の本丸）', () => {
    // 非匿名の ALWAYS は公開直後から全員が results に落ちる。導線が無いと誰も回答できない。
    expect(cta({ hasResponded: false })).toBe(true)
  })

  it('回答済み＋複数回答不可 → 回答導線は出ない', () => {
    expect(cta({ hasResponded: true, allowMultipleSubmissions: false })).toBe(false)
  })

  it('回答済み＋複数回答可 → 回答導線が出る（回答を修正できる）', () => {
    expect(cta({ hasResponded: true, allowMultipleSubmissions: true })).toBe(true)
  })

  it('CLOSED では回答導線が出ない（境界）', () => {
    expect(cta({ status: 'CLOSED', hasResponded: false })).toBe(false)
    expect(cta({ status: 'CLOSED', hasResponded: true, allowMultipleSubmissions: true })).toBe(
      false,
    )
  })

  it('DRAFT では回答導線が出ない', () => {
    expect(cta({ status: 'DRAFT' })).toBe(false)
  })
})
