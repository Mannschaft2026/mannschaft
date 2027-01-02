import type { SurveyResultsWithheldReason } from '~/types/survey'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

/**
 * 結果・チーム別内訳の取得が、匿名を守るために断られたときの理由を読み取る（CMP-261231-0026）。
 *
 * 伏せるかどうかは BE だけが判定する。FE は回答数や公開設定から判定せず、BE が返した理由を示す
 * （詳細画面は詳細応答の `resultsWithheldReason`、取得する側の部品は 403 の業務コード）。
 * 権限なしなど他の 403 と、それ以外の失敗は `null` を返す。
 */
export function resultsWithheldReasonFromError(error: unknown): SurveyResultsWithheldReason | null {
  if (getLoadErrorHttpStatus(error) !== 403) return null
  switch (getApiErrorCode(error)) {
    case 'SURVEY_025':
      return 'BEFORE_CLOSE'
    case 'SURVEY_026':
      return 'FEW_RESPONDENTS'
    default:
      return null
  }
}
