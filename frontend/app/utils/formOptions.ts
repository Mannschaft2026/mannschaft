/**
 * フォーム項目の選択肢（optionsJson）の解釈と検査。
 * 規則は BE の FormFieldOptions（B14・D4）と同じ。どの関数も例外を投げない。
 */
export type ParsedFormOptions =
  | { broken: false, options: string[] }
  | { broken: true, options: [] }

export type FormOptionsError = 'empty' | 'blank' | 'duplicate'

/** 文字列配列として読む。未設定（null・空白だけ）は 0 件。JSON でない・文字列配列でないものは broken。 */
export function parseOptionsJson(optionsJson: string | null | undefined): ParsedFormOptions {
  if (!optionsJson || !optionsJson.trim()) return { broken: false, options: [] }
  try {
    const parsed: unknown = JSON.parse(optionsJson)
    if (Array.isArray(parsed) && parsed.every((v): v is string => typeof v === 'string')) {
      return { broken: false, options: parsed }
    }
  } catch (error) {
    // JSON として読めないものだけを「壊れている」にする。それ以外の失敗は隠さない。
    if (!(error instanceof SyntaxError)) throw error
  }
  return { broken: true, options: [] }
}

/** 保存できる選択肢かを調べる。問題なければ null。重複は前後の空白を除いて比べる。 */
export function validateOptions(options: readonly string[]): FormOptionsError | null {
  if (options.length === 0) return 'empty'
  const trimmed = options.map((option) => option.trim())
  if (trimmed.includes('')) return 'blank'
  if (new Set(trimmed).size !== trimmed.length) return 'duplicate'
  return null
}

export function serializeOptions(options: readonly string[]): string {
  return JSON.stringify(options)
}
