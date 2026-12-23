<script setup lang="ts">
/**
 * 時給の金額入力欄（CMP-260913-1250 / Codex 検分の是正）。
 *
 * <h2>値をクランプしない【重要】</h2>
 * `InputNumber` に `min` を置かない。`:min="1"` を置くと 0 を入力した時点で黙って ¥1 に
 * 丸められ、検証を素通りして「時給 1 円」が保存されてしまう（実機で再現した欠陥）。
 * 上限の `max` も置かない。入力値はそのまま保持し、画面側で弾いて理由をここに表示する。
 *
 * <h2>打鍵中の再描画では欄の文字列を保つ【重要】（CMP-261223-1612）</h2>
 * 内側の InputText は `value` に最後に確定した値を持つため、打鍵中に再描画が起きると
 * （案内の解除で `invalid` や `aria-describedby` が変わる）打った内容が確定値へ巻き戻る。
 * 打鍵の値を `v-model` へ流して追随させる方法は、数値にならない途中の「-」が消えて
 * 負数が正の金額に化けるので採らない。再描画の前後で欄の文字列とカーソルをそのまま保つ。
 * 親が値を差し替えた再描画では保たない。
 *
 * <h2>欄を離れた時点の検証は commit で行う【重要】</h2>
 * PrimeVue は `blur` を emit した後に `v-model` を更新するため、`blur` で読む値は古い。
 * 確定値が届く `update:model-value`（欄を離れる・Enter）で `commit` を上げる。
 *
 * <h2>欄に入るクリック・タップでは全選択する（CMP-261223-1612）</h2>
 * 選ばずに打つと既存の金額の途中に数字が挟まる（¥1,150 に 1200 と打つと ¥11,120,050）。
 * `highlightOnFocus` はフォーカス時に選ぶため、直後の mouseup とクリック時のカーソル移動
 * （PrimeVue の initCursor）で選択が外れ、欄の外からのドラッグ選択もできなくなる。
 * そこで欄の外からのクリックが終わった後（click）に選ぶ。
 * フォーカス済みの欄のクリックとドラッグ選択には手を出さない。
 *
 * 欄を離れるときは画面の選択範囲を消す。全選択が残ったまま次にその中を押すと、ブラウザが
 * click の後でカーソル位置へ畳んでしまい全選択にならない（highlightOnFocus の blur と同じ処理）。
 *
 * <h2>aria-describedby は Pass Through で内側の input に渡す【重要】</h2>
 * PrimeVue の `InputNumber` は `inheritAttrs: false` であり、未定義の属性は内側の
 * `<input>` ではなくルートの `<span>` に付く。素のままではスクリーンリーダーが
 * エラー説明を入力欄に関連付けられないため、`pt.pcInputText.root` 経由で渡す
 * （`pcInputText` が実際の `<input>` を描画する InputText。primevue 4.5.5 の
 * inputnumber/index.mjs で確認）。
 *
 * <h2>エラーの解除は input イベントで行う【重要】</h2>
 * `InputNumber` は打鍵中に `v-model` を更新せず、主に blur 時に書き戻す。
 * そのため `v-model` の watch では打鍵中にエラーを消せず、直している間も赤いまま残る。
 * 打鍵ごとに発火する `input` イベント（primevue の emits: ['input','focus','blur']）で
 * `clear-error` を上げる。
 */
const props = defineProps<{
  /** 入力中の時給。未入力は null。 */
  modelValue: number | null
  /** 表示中の検証エラー文言。null ならエラー無し。 */
  errorMessage: string | null
  /** エラー説明要素の id（`aria-describedby` と対で使う）。 */
  errorId: string
}>()

const emit = defineEmits<{
  'update:modelValue': [value: number | null]
  /** 欄の値が確定した（欄を離れた・Enter）。 */
  commit: [value: number | null]
  /** 利用者が値を直し始めたので、表示中のエラーを解除してよい。 */
  'clear-error': []
}>()

const root = ref<HTMLElement>()
let renderedValue = props.modelValue
let typed: { text: string; start: number | null; end: number | null } | null = null

onBeforeUpdate(() => {
  const input = root.value?.querySelector('input')
  const replaced = props.modelValue !== renderedValue
  renderedValue = props.modelValue
  typed = !input || replaced ? null : { text: input.value, start: input.selectionStart, end: input.selectionEnd }
})

onUpdated(() => {
  const input = root.value?.querySelector('input')
  if (!input || !typed || input.value === typed.text) return
  input.value = typed.text
  // フォーカスが無い欄のカーソルは動かさない
  if (input === document.activeElement) input.setSelectionRange(typed.start, typed.end)
})

function onModelUpdate(value: number | null) {
  emit('update:modelValue', value)
  emit('commit', value)
}

/** このクリックで欄に入ろうとしているか（タップも mousedown を経る）。 */
let enteringByPointer = false

function onPointerDown(event: MouseEvent) {
  const input = event.target
  enteringByPointer = input instanceof HTMLInputElement && input !== document.activeElement
}

function onBlur() {
  window.getSelection()?.removeAllRanges()
}

function onClick(event: MouseEvent) {
  const input = event.target
  if (!enteringByPointer || !(input instanceof HTMLInputElement)) return
  enteringByPointer = false
  // 範囲があるのは利用者がドラッグで選んだとき。上書きしない
  if (input.selectionStart === input.selectionEnd) input.select()
}
</script>

<template>
  <!-- クリックは内側の input から上がってくるものを受ける（PrimeVue のカーソル移動より後に走る） -->
  <div ref="root" class="flex flex-col gap-2" @mousedown="onPointerDown" @click="onClick">
    <InputNumber
      id="hourly-rate-input"
      :model-value="modelValue"
      mode="currency"
      currency="JPY"
      locale="ja-JP"
      class="w-full"
      :invalid="errorMessage !== null"
      :pt="{ pcInputText: { root: { 'aria-describedby': errorMessage !== null ? errorId : undefined } } }"
      data-testid="hourly-rate-input"
      @update:model-value="onModelUpdate"
      @input="emit('clear-error')"
      @blur="onBlur"
    />
    <small
      v-if="errorMessage"
      :id="errorId"
      class="text-red-600 dark:text-red-400"
      data-testid="hourly-rate-error"
    >
      {{ errorMessage }}
    </small>
  </div>
</template>
