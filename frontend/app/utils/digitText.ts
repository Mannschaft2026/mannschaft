/**
 * 数値・ID の入力の正規化。不変条件: 数字として読み替えるのは半角 `[0-9]` と全角 `[０-９]` だけ。NFKC は使わない
 * （丸数字・上付き・ローマ数字まで数字になり、画面の表示と違う値を送る）。
 */
const FULLWIDTH_DIGIT = /[０-９]/g
const FULLWIDTH_OFFSET = '０'.charCodeAt(0) - '0'.charCodeAt(0)

/** 全角数字だけを半角にする。ほかの文字は変えない。 */
export function toHalfWidthDigits(text: string): string {
  return text.replace(FULLWIDTH_DIGIT, digit => String.fromCharCode(digit.charCodeAt(0) - FULLWIDTH_OFFSET))
}

/** ID の入力の値。数字だけでできた、安全に扱える正の整数でなければ null（空白・符号も受け付けない）。 */
export function parseIdText(text: string): number | null {
  const digits = toHalfWidthDigits(text)
  if (!/^[0-9]+$/.test(digits)) return null
  const value = Number(digits)
  return Number.isSafeInteger(value) && value > 0 ? value : null
}
