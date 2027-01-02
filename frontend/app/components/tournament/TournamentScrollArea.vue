<script setup lang="ts">
/**
 * F08.7 大会の表の横送りの枠（順位表・トーナメント表。CMP-261216-1827 確認アリシゼーション D）。
 *
 * スマホ幅で表が枠より広いとき、横に送れることを目と読み上げの両方で示す:
 *   - 表の上に「横にスクロールできます」の案内（はみ出すときだけ）
 *   - 右にまだ続きがあるあいだは右端に影（右端まで送ったら消す。影は飾りなので読み上げない）
 *   - 送れる領域は role="region"・名前（label）・tabindex=0 でキーボードから focus して矢印で送れ、案内を aria-describedby に持つ
 *
 * 横に送る箱は既定では本部品の中の div（overflow-x-auto）。PrimeVue の DataTable のように部品が自分で送りの箱を持つときは
 * `target` にその箱のセレクタ（例 `.p-datatable-table-container`）を渡す（固定列を保つため DataTable の送りをそのまま使う）。
 * はみ出しの判定は描画後のブラウザでだけ行う（SSR では案内も影も出さない。hydration の後に出る）。
 */
const props = defineProps<{
  /** 送れる領域の名前（読み上げ用。例: 順位表）。 */
  label: string
  /** 中の部品が持つ横送りの箱のセレクタ。省略時は本部品の div を送る。 */
  target?: string
}>()

const { t } = useI18n()
const hintId = useId()

const root = ref<HTMLElement | null>(null)
const own = ref<HTMLElement | null>(null)
const overflowing = ref(false)
const atEnd = ref(true)

let scroller: HTMLElement | null = null
let observer: ResizeObserver | null = null

function measure() {
  const el = scroller
  if (!el) return
  overflowing.value = el.scrollWidth > el.clientWidth + 1
  atEnd.value = el.scrollLeft + el.clientWidth >= el.scrollWidth - 1
}

/** 送れる領域の属性（はみ出すときだけ focus できる領域にする。はみ出さない表に余計な tab 停止を作らない）。 */
function applyAttributes() {
  const el = scroller
  if (!el) return
  if (overflowing.value) {
    el.setAttribute('role', 'region')
    el.setAttribute('aria-label', props.label)
    el.setAttribute('tabindex', '0')
    el.setAttribute('aria-describedby', hintId ?? '')
  }
  else {
    for (const a of ['role', 'aria-label', 'tabindex', 'aria-describedby']) el.removeAttribute(a)
  }
}

onMounted(() => {
  const found = props.target ? root.value?.querySelector<HTMLElement>(props.target) : null
  // 中の部品の DOM が変わって送りの箱が見つからないときは、手がかりが黙って消えないよう開発時に知らせる
  if (import.meta.dev && props.target && !found) console.warn(`[TournamentScrollArea] target "${props.target}" が見つからない`)
  scroller = found ?? own.value
  if (!scroller) return
  scroller.addEventListener('scroll', measure, { passive: true })
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(measure)
    observer.observe(scroller)
    if (scroller.firstElementChild) observer.observe(scroller.firstElementChild)
  }
  window.addEventListener('resize', measure)
  measure()
})

onBeforeUnmount(() => {
  scroller?.removeEventListener('scroll', measure)
  observer?.disconnect()
  window.removeEventListener('resize', measure)
  scroller = null
})

watch([overflowing, () => props.label], applyAttributes, { flush: 'post' })
</script>

<template>
  <div ref="root" class="space-y-1">
    <p
      v-if="overflowing"
      :id="hintId"
      class="flex items-center gap-1 text-xs text-surface-500"
      data-testid="scroll-hint"
    >
      <i class="pi pi-arrows-h text-xs" aria-hidden="true" />
      <span>{{ t('tournament.scrollHint') }}</span>
    </p>
    <div class="relative">
      <div v-if="target" class="min-w-0">
        <slot />
      </div>
      <div v-else ref="own" class="overflow-x-auto" data-testid="scroll-area">
        <slot />
      </div>
      <div
        v-if="overflowing && !atEnd"
        class="pointer-events-none absolute inset-y-0 right-0 w-8 bg-gradient-to-l from-surface-900/15 to-transparent dark:from-black/40"
        aria-hidden="true"
        data-testid="scroll-shadow"
      />
    </div>
  </div>
</template>
