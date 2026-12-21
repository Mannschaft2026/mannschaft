/**
 * PrimeVue DatePicker の手入力（キーボード入力）欠陥の根治パッチ。CMP-260910-1557。
 *
 * ## 欠陥の構造
 * PrimeVue 4.5.4 の `DatePicker` は入力欄を
 * `<InputText :defaultValue="inputFieldValue" @input="onInput">` として描画する。
 * `InputText`（正確には `BaseEditableHolder`）は `defaultValue` の変化を
 * `d_value` に写し、テンプレートで `:value="d_value"` と DOM を完全制御している。
 *
 * その結果、1打鍵ごとに `onInput` がモデルを更新すると
 * `inputFieldValue`（`formatValue` によるゼロ詰め済みの整形文字列）が変わり、
 * Vue が「利用者がいま打っている途中の文字列」を整形済み文字列で上書きする。
 * さらに `DatePicker` の `updated()` が打鍵前のキャレット位置を復元するため、
 * 桁が1つずれた位置に次の文字が挿入される。
 *
 *   `2026/09/3` と打つ → モデルが 2026-09-03 に確定 → DOM が `2026/09/03` に
 *   書き換わり、キャレットは末尾の1文字前 → 次に `0` を打つと `2026/09/003`
 *   → 最終的に 2026-09-03 が無警告で保存される。
 *
 * ## 対処
 * `onInput` を差し替え、
 *  1. 打鍵された文字列を区切り文字・全角数字について正規化してから解釈する
 *     （`2026-09-30` のようなハイフン区切りが黙って空欄になるのを防ぐ）
 *  2. モデル更新に伴う DOM 書き換えのあと、利用者が実際に打った文字列と
 *     キャレット位置を復元する
 * の2点を行う。DatePicker のコンポーネント定義そのものを差し替えるため、
 * アプリ内の全 `<DatePicker>`（PrimeVue の自動インポート経由を含む）に一括で効く。
 */
import { nextTick } from 'vue'
import type { DatePickerBlurEvent } from 'primevue/datepicker'

/** 全角数字 → 半角数字。 */
const FULLWIDTH_DIGIT = /[０-９]/g
/** 日付の区切りとして利用者が打ちうる文字（時刻のコロンは含めない）。 */
const SEPARATOR_CANDIDATE = /[-./／・－‐]/g
/** 和暦表記でない「年月日」区切り。 */
const YEAR_MONTH = /[年月]/g
const DAY_SUFFIX = /日/g

const acceptedManualInputs = new WeakSet<Event>()
const lastManualInputText = new WeakMap<HTMLInputElement, string>()

/** この input イベントの入力が DatePicker のモデルに受理されたかを返す。 */
export function isAcceptedDatePickerManualInput(event: Event): boolean {
  return acceptedManualInputs.has(event)
}

/** PrimeVue が blur で旧モデルを描画し直す欄に、修正対象の入力を残す。 */
export function keepInvalidDatePickerText(event: DatePickerBlurEvent, invalid: boolean): void {
  const input = event.originalEvent.target
  if (!invalid || !(input instanceof HTMLInputElement)) return

  // ブラウザのキー操作では blur が届く前に DOM が旧モデルへ戻ることがある。
  // 実際の input イベントで見た編集値を、PrimeVue の blur 後に表示する。
  const text = lastManualInputText.get(input)
  if (text === undefined) return
  queueMicrotask(() => {
    void nextTick(() => {
      if (lastManualInputText.get(input) === text) input.value = text
    })
  })
}

/** `dateFormat`（例: `yy/mm/dd`）が使う区切り文字を取り出す。 */
export function resolveDateSeparator(dateFormat: string): string | null {
  const matched = dateFormat.match(/[^a-zA-Z]/)
  return matched ? matched[0] : null
}

/**
 * PrimeVue が1つの入力欄に複数の日付を収めるときの「日付どうしの区切り」。
 * `DatePicker.parseValue()` の実装に合わせてある
 * （range は `text.split(' - ')`、multiple は `text.split(',')`）。
 */
const VALUE_SEPARATOR: Record<string, string> = {
  range: ' - ',
  multiple: ',',
}

/** 1つの日付として解釈されるべき部分文字列だけを正規化する。 */
function normalizeSingleDate(text: string, separator: string | null): string {
  let normalized = text.replace(FULLWIDTH_DIGIT, (char) =>
    String.fromCharCode(char.charCodeAt(0) - 0xfee0),
  )

  if (separator === null) return normalized

  normalized = normalized.replace(YEAR_MONTH, separator).replace(DAY_SUFFIX, '')
  normalized = normalized.replace(SEPARATOR_CANDIDATE, separator)

  return normalized
}

/**
 * 手入力された文字列を `dateFormat` が期待する表記に正規化する。
 * 入力途中の文字列（`2026/09/3` など）は壊さない。
 *
 * `selectionMode` が `range` / `multiple` のときは、**日付どうしの区切りで
 * 一旦分割してから各日付を個別に正規化し、区切りで繋ぎ直す**。
 * これをしないと、`dateFormat="yy/mm/dd"` の範囲選択で
 * `2026/09/01 - 2026/09/30` の ` - ` まで `/` に置換され、
 * `parseValue()` が終了日を分割できずモデルが更新されなくなる
 * （区切り文字の正規化が日付の区切りと値の区切りを取り違える）。
 */
export function normalizeManualDateInput(
  text: string,
  dateFormat: string,
  selectionMode = 'single',
): string {
  if (!text) return text

  const separator = resolveDateSeparator(dateFormat)
  const valueSeparator = VALUE_SEPARATOR[selectionMode]

  if (valueSeparator === undefined) {
    return normalizeSingleDate(text, separator)
  }

  return text
    .split(valueSeparator)
    .map((part) => normalizeSingleDate(part, separator))
    .join(valueSeparator)
}

/** PrimeVue の DatePicker コンポーネント定義（必要な口だけを型で記述する）。 */
interface DatePickerInternals {
  input?: HTMLInputElement | null
  typeUpdate: boolean
  datePattern: string
  hourFormat: string
  selectionMode: string
  updateModelType: string
  $refs: Record<string, { $el?: { style?: CSSStyleDeclaration } } | undefined>
  parseValue(text: string): unknown
  isValidSelection(value: unknown): boolean
  isSelectable(day: number, month: number, year: number, otherMonth: boolean): boolean
  formatValue(value: unknown): string
  updateModel(value: unknown): void
  updateCurrentMetaData(): void
  $emit(event: string, payload: unknown): void
}

interface PatchableComponent {
  methods?: Record<string, unknown>
  __mannschaftManualInputFixApplied?: boolean
}

/**
 * DatePicker コンポーネント定義に手入力の根治パッチを当てる。冪等（二重適用しない）。
 *
 * 引数を `unknown` で受けるのは、PrimeVue が公開する `DefineComponent<…>` 型が
 * オプショナルなプロパティしか持たない構造体（弱い型）と互換でないため
 * （TS2559）。ここでは実体がオプション定義オブジェクトであることを実行時に
 * 確かめてから扱う。`any` は使わない。
 */
export function applyDatePickerManualInputFix(component: unknown): void {
  if (typeof component !== 'object' || component === null) return

  const target = component as PatchableComponent
  if (!target.methods || target.__mannschaftManualInputFixApplied) return
  target.__mannschaftManualInputFixApplied = true

  const populateTime = target.methods.populateTime
  if (typeof populateTime === 'function') {
    const originalPopulateTime = populateTime as (
      this: DatePickerInternals,
      value: Date,
      timeString: string,
      ampm?: string,
    ) => void
    target.methods.populateTime = function (
      this: DatePickerInternals,
      value: Date,
      timeString: string,
      ampm?: string,
    ): void {
      // PrimeVue 4.5.5 は24時間形式でも省略されたAM/PMを小文字化する。
      const meridiem = this.hourFormat === '24' && ampm === undefined ? '' : ampm
      originalPopulateTime.call(this, value, timeString, meridiem)
    }
  }

  target.methods.onInput = function (this: DatePickerInternals, event: Event): void {
    const target = event.target as HTMLInputElement
    const typed = target.value
    lastManualInputText.set(target, typed)
    const caret = target.selectionStart ?? typed.length

    try {
      const clearIconStyle = this.$refs.clearIcon?.$el?.style
      if (clearIconStyle) {
        clearIconStyle.display = typed.length === 0 ? 'none' : 'block'
      }

      const value = this.parseValue(
        normalizeManualDateInput(typed, this.datePattern, this.selectionMode),
      )

      // PrimeVue 4.5.5 の複数選択は、選択不可の日を含む配列も許可する場合がある。
      const allDatesSelectable = !Array.isArray(value) || value.every((date: unknown) =>
        date instanceof Date && this.isSelectable(date.getDate(), date.getMonth(), date.getFullYear(), false),
      )
      if ((typed === '' || value != null) && allDatesSelectable && this.isValidSelection(value)) {
        this.typeUpdate = true
        this.updateModel(this.updateModelType === 'string' ? this.formatValue(value) : value)
        this.updateCurrentMetaData()
        acceptedManualInputs.add(event)
      }
    } catch {
      // parseValue は入力途中の文字列に対して例外を投げる（PrimeVue の仕様）。
      // 途中状態ではモデルを更新しないだけで、打鍵が進めば確定する。
      // 例外を握りつぶしているのではなく「まだ日付として読めない」という正常系である。
    }

    // 親の入力バリデーションも再描画を予約するため、先にイベントを届ける。
    this.$emit('input', event)

    // モデル更新に伴う InputText の DOM 再描画は、利用者が打った文字列を
    // 整形済み文字列で上書きしてしまう。打鍵内容とキャレットを取り戻す。
    void nextTick(() => {
      const input = this.input
      if (!input) return
      if (input.value !== typed) {
        input.value = typed
        input.setSelectionRange(caret, caret)
      }
    })
  }
}
