/**
 * 締め後訂正の摘要（content）の言語に依存しない摘要コード（CMP-260909-2152 実機の気付き）。
 *
 * 画面が自動で付ける摘要は、操作した人の画面の言語の文言ではなくコードで保存し、表示する側で訳す
 * （同じ締めの履歴を別の言語の利用者・ネイティブアプリが読んでも、保存した人の言語に引きずられない）。
 * 利用者が自由に書いた摘要（API の直接利用など）はそのまま表示する。
 */
export const CORRECTION_CONTENT_CODES = ['UNCOUNTED_SHIFT_ADD'] as const

export type CorrectionContentCode = typeof CORRECTION_CONTENT_CODES[number]

/** 締め後に未計上だった勤務の追加（一覧のワンクリック追加が付ける摘要）。 */
export const UNCOUNTED_SHIFT_ADD_CONTENT: CorrectionContentCode = 'UNCOUNTED_SHIFT_ADD'

function isCorrectionContentCode(content: string): content is CorrectionContentCode {
  return (CORRECTION_CONTENT_CODES as readonly string[]).includes(content)
}

/** 摘要の表示用の文言。摘要コードは画面の言語に訳し、それ以外（自由記述）はそのまま返す。 */
export function correctionContentLabel(content: string | null | undefined, t: (key: string) => string): string {
  if (!content) return ''
  return isCorrectionContentCode(content) ? t(`shiftBudget.correctionContent.${content}`) : content
}
