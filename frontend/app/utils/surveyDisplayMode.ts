import type { SurveyResultsWithheldReason, SurveyStatus } from '~/types/survey'

/**
 * アンケート詳細画面の表示モード。
 *
 * - `draft`: DRAFT のプレビュー。設問追加・公開などの管理導線は画面側が詳細応答の
 *   `viewerCanManage`（BE の管理操作認可と同一判定。作成者 or ADMIN／MANAGE_SURVEYS 保有
 *   DEPUTY_ADMIN）で出し分ける。**ロール名で出し分けてはならない**（CMP-041）
 * - `response`: 回答フォーム（SurveyResponseForm）
 * - `results`: 集計パネル
 * - `results-withheld-privacy`: 匿名を守るため結果を伏せている理由の説明
 * - `closed-no-permission`: 締切済みかつ結果閲覧権限なし
 * - `concealed-from-support-access`: サポート閲覧中の匿名アンケート。回答も結果も出さない
 */
export type SurveyDisplayMode =
  | 'response'
  | 'results'
  | 'results-withheld-privacy'
  | 'results-forbidden'
  | 'closed-no-permission'
  | 'concealed-from-support-access'
  | 'draft'

/** {@link resolveSurveyDisplayMode} の引数。 */
export interface SurveyDisplayModeInput {
  /** アンケートの状態。 */
  status: SurveyStatus | undefined
  /** 結果閲覧権限（設計書 §権限判定）。 */
  canViewResults: boolean
  /**
   * 匿名を守るため結果を伏せる理由。詳細応答の `resultsWithheldReason` をそのまま渡す
   * （判定は BE だけが行う。CMP-261231-0026）。
   */
  resultsWithheldReason: SurveyResultsWithheldReason | null
  /** 自分が既に回答済みか。詳細レスポンスの `hasResponded` をそのまま渡す。 */
  hasResponded: boolean
  /** 複数回答が許可されているか（BE `allow_multiple_submissions`）。 */
  allowMultipleSubmissions: boolean
  /**
   * 結果画面の回答導線（「このアンケートに回答する」）が押されたか。
   * 押されている間だけ回答フォームへ切り替える。
   */
  responseRequested: boolean
  /**
   * サーバーが結果閲覧を拒否した（403）か。
   *
   * FE の `canViewResults` は `ALL_MEMBERS` を無条件に真とする**楽観判定**だが、
   * BE は `ALWAYS` の閲覧範囲を**配信母集団に限定**している
   * （設計書 docs/features/F05.4_survey_vote.md L107-112）。そのため
   *   - `TARGETED` 配信の名簿外メンバー
   *   - `includeSupporters = false` の組織配信で除外された SUPPORTER
   * には、結果パネルも回答導線も出るのに BE が拒否する「押せるのに必ず失敗する導線」が
   * 生じていた。判定はサーバーに委ね、その結果をここに渡すこと。
   */
  resultsForbidden: boolean
  /** サポート閲覧中の匿名アンケートか（F10.9 §7.2.1）。回答の有無や権限より優先して伏せる。 */
  concealedFromSupportAccess: boolean
}

/** {@link shouldShowRespondCta} の引数。 */
export interface RespondCtaInput {
  status: SurveyStatus | undefined
  hasResponded: boolean
  allowMultipleSubmissions: boolean
  /** 匿名を守るため結果を伏せる理由（{@link SurveyDisplayModeInput.resultsWithheldReason} と同じ値）。 */
  resultsWithheldReason: SurveyResultsWithheldReason | null
}

/**
 * 結果画面に回答導線（CTA）を出すべきか。
 *
 * ## なぜ結果画面に回答導線が要るのか
 *
 * `ALL_MEMBERS`（BE の `ALWAYS`）は「未回答 MEMBER も結果画面に直接遷移できる」のが仕様である
 * （設計書 docs/features/F05.4_survey_vote.md L1377 付近「結果閲覧権限の判定」）。
 * つまり結果画面が出ること自体は正しい。**欠けていたのは「そこから回答できないこと」**だった。
 *
 * `SurveyResultsPanel` には回答導線が無いため、`ALWAYS` の記名アンケートは公開直後から
 * 未回答者が結果画面に固定され、UI から回答を集めきれなくなっていた。
 *
 * 分岐を引っくり返して `response` を優先させると上記の仕様に反するため、
 * **結果画面側に回答導線を置く**ことで解く。
 *
 * 条件:
 *   - `PUBLISHED` である（`DRAFT`/`CLOSED` は回答を受け付けない）
 *   - 伏せる理由が `FEW_RESPONDENTS` でない（この理由は必ず締切後。`PUBLISHED` のまま回答期限を
 *     過ぎたアンケートも含み、回答しても BE が 409 で断る）
 *   - 未回答である、または複数回答が許可されている（回答の修正が可能）
 */
export function shouldShowRespondCta(input: RespondCtaInput): boolean {
  if (input.status !== 'PUBLISHED') return false
  if (input.resultsWithheldReason === 'FEW_RESPONDENTS') return false
  if (!input.hasResponded) return true
  // 回答済みでも、複数回答が許可されていれば回答し直せる
  return input.allowMultipleSubmissions
}

/**
 * 表示モードを決める。分岐の優先順位そのものを単体テストで固定するために純関数へ切り出す。
 *
 * ## 結果を伏せることが回答導線を食い潰さないこと（重要）
 *
 * 匿名アンケートの結果は受付中は必ず伏せられる。伏せる画面を `response` より先に出すと、
 * 未回答者が回答フォームへ到達しにくくなる。伏せるのは結果だけであり、回答は妨げない:
 *   - 締切前かつ未回答 → `response`（回答してもらう。伏せる理由は画面側がフォームの下に添える）
 *   - 回答済み、または締切後（`PUBLISHED` のまま回答期限を過ぎた場合を含む）
 *     → `results-withheld-privacy`（理由を説明）
 *
 * 伏せる理由があるときは BE の `viewerCanViewResults` が false になるため、`results-forbidden`
 * （権限なし）より先に判定する。
 */
export function resolveSurveyDisplayMode(input: SurveyDisplayModeInput): SurveyDisplayMode {
  const {
    status,
    canViewResults,
    resultsWithheldReason,
    hasResponded,
    allowMultipleSubmissions,
    responseRequested,
    resultsForbidden,
    concealedFromSupportAccess,
  } = input

  // DRAFT はプレビュー画面。ここでは「下書きである」ことだけを表し、管理導線（設問追加・公開）の
  // 出し分けは画面側が viewerCanManage で行う（CMP-041）。この関数に認可判定を持ち込むと、
  // BE の判定点と二重の正本ができて食い違う。
  if (status === 'DRAFT') return 'draft'

  // 回答の有無・権限・締切のどれで分けても、答えたかどうかが画面から分かってしまうため、先に決める。
  if (concealedFromSupportAccess) return 'concealed-from-support-access'

  // 結果画面・伏せた説明の回答導線が押されているか。
  // 導線を出せない状態（CLOSED・回答済みで複数回答不可）では効かせない。
  const canRespond = shouldShowRespondCta({
    status,
    hasResponded,
    allowMultipleSubmissions,
    resultsWithheldReason,
  })
  const respondRequested = responseRequested && canRespond

  if (resultsWithheldReason) {
    if (respondRequested || (canRespond && !hasResponded)) return 'response'
    return 'results-withheld-privacy'
  }

  if (canViewResults) {
    // サーバーが拒否したなら、FE の楽観判定より**サーバーの判定を優先**する。
    // 配信対象外のユーザーは結果も見られず回答もできないため、集計も回答導線も出さず、
    // 権限が無い旨を正直に伝える。
    if (resultsForbidden) return 'results-forbidden'

    // 結果画面の回答導線が押されたら回答フォームへ。
    if (respondRequested) return 'response'

    // 設計書 docs/features/F05.4_survey_vote.md L1377〜「結果閲覧権限の判定」に準拠:
    // 結果閲覧権限を持つユーザーは、回答可否より優先して結果画面を表示する。
    // （未回答者が結果画面に固定されないよう、結果画面には回答導線を置くこと。
    //   shouldShowRespondCta の説明を参照）
    return 'results'
  }

  // 結果閲覧不可の場合のフォールバック分岐。
  // PUBLISHED: 未回答も回答済みも 'response'（SurveyResponseForm 側で「回答済み」表示へ）。
  if (status === 'PUBLISHED') return 'response'

  // CLOSED かつ結果閲覧権限なし → 非公開メッセージ。
  return 'closed-no-permission'
}
