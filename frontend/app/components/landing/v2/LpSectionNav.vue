<script setup lang="ts">
/**
 * LP v2: 画面の横に出す「いまどこにいるか」ナビ（スクロールスパイ）。
 *
 * セクションごとの点と、スクロール量に比例して伸びる線で現在地を示す。点を押すとそのセクションへ移動する。
 * 現在地はセクションの実際の位置から計算する（画面中央での交差判定だと短いセクションを取りこぼすため）。
 * 画面の左端に置く。lg 以上は現在地のラベルを常に出し（他はホバーで表示）、それより狭い幅は点だけの細いレールにする。
 * 点（8〜12px）のタップ領域は WCAG 2.2 のターゲットサイズ（24px 以上）を満たすよう、リンク側（24px 四方）で確保する。
 */
const { t } = useI18n()

const items = computed(() => [
  { id: 'lp-hero', label: t('landing.v2.sections.top') },
  { id: 'lp-scope', label: t('landing.v2.sections.scope') },
  { id: 'lp-vision', label: t('landing.v2.vision.label') },
  { id: 'lp-features', label: t('landing.v2.sections.features') },
  { id: 'lp-usecases', label: t('landing.v2.sections.usecases') },
  { id: 'lp-pwa', label: t('landing.v2.sections.pwa') },
  { id: 'lp-trust', label: t('landing.v2.sections.trust') },
  { id: 'lp-cta', label: t('landing.v2.sections.cta') },
])

const activeIndex = ref(0)
const progress = ref(0)

// 固定ヘッダー（h-16）の高さ
const HEADER_OFFSET = 64
// セクションの先頭がヘッダー下からこの割合（画面高さ比）まで上がってきたら、そのセクションを現在地にする
const ACTIVATE_RATIO = 0.3
// ページ末尾で後半の短いセクションどうしが重ならないよう、切り替え位置の最小間隔（px）
const MIN_GAP = 48

/**
 * 各セクションの「切り替え位置」（そのセクションが現在地になる scrollY）を求める。
 * ページ末尾は最後までスクロールしきれないため、最大スクロール量に収まるよう後ろから詰め、
 * 必ず単調増加にする（短いセクションが末尾付近にあっても全セクションに到達できる）。
 */
function anchors(): number[] {
  const vh = window.innerHeight
  const maxScroll = document.documentElement.scrollHeight - vh
  const list = items.value.map((item) => {
    const el = document.getElementById(item.id)
    if (!el) return 0
    const top = el.getBoundingClientRect().top + window.scrollY
    return Math.max(0, top - HEADER_OFFSET - vh * ACTIVATE_RATIO)
  })
  list[0] = 0
  let limit = maxScroll
  for (let i = list.length - 1; i > 0; i--) {
    list[i] = Math.min(list[i]!, limit)
    limit = list[i]! - MIN_GAP
  }
  return list
}

function update() {
  const a = anchors()
  const y = window.scrollY
  let idx = 0
  for (let i = 0; i < a.length; i++) if (y >= a[i]! - 1) idx = i
  activeIndex.value = idx
  // 線は点と点の間をスクロール量に比例して伸ばす
  const last = a.length - 1
  if (idx >= last) {
    progress.value = 1
  } else {
    const span = a[idx + 1]! - a[idx]!
    const frac = span > 0 ? Math.min(1, Math.max(0, (y - a[idx]!) / span)) : 0
    progress.value = (idx + frac) / last
  }
}

let ticking = false
function onScroll() {
  if (ticking) return
  ticking = true
  requestAnimationFrame(() => {
    ticking = false
    update()
  })
}

onMounted(() => {
  update()
  window.addEventListener('scroll', onScroll, { passive: true })
  window.addEventListener('resize', onScroll)
})

onBeforeUnmount(() => {
  window.removeEventListener('scroll', onScroll)
  window.removeEventListener('resize', onScroll)
})

// 押したセクションの見出しがヘッダーの直下に来るように移動する。
// ただし末尾付近で詰めた切り替え位置より手前にならないよう、そのセクションが現在地になる範囲へ収める
function jump(idx: number) {
  const item = items.value[idx]
  const el = item ? document.getElementById(item.id) : null
  if (!el) return
  const a = anchors()
  const natural = el.getBoundingClientRect().top + window.scrollY - HEADER_OFFSET
  const upper = idx < a.length - 1 ? a[idx + 1]! - 1 : Number.POSITIVE_INFINITY
  const top = Math.min(Math.max(natural, a[idx]!), upper)
  const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  window.scrollTo({ top, behavior: reduce ? 'auto' : 'smooth' })
}
</script>

<template>
  <nav
    :aria-label="t('landing.v2.sections.nav_label')"
    class="fixed left-0 top-1/2 z-40 -translate-y-1/2 md:left-6"
  >
    <ol class="relative flex flex-col gap-0 md:gap-2">
      <!-- レール（背景）と進んだ分の線 -->
      <span
        aria-hidden="true"
        class="absolute bottom-3 left-[5px] top-3 w-0.5 rounded-full bg-surface-300/70 dark:bg-surface-600"
      />
      <span
        aria-hidden="true"
        class="absolute left-[5px] top-3 w-0.5 origin-top rounded-full bg-primary transition-[height] duration-150 ease-out motion-reduce:transition-none"
        :style="{ height: `calc((100% - 1.5rem) * ${progress})` }"
      />
      <li v-for="(item, idx) in items" :key="item.id" class="group relative flex items-center justify-start">
        <a
          :href="`#${item.id}`"
          :aria-current="idx === activeIndex ? 'location' : undefined"
          class="flex h-6 min-w-6 items-center gap-3 rounded-full pl-0.5 md:pl-0 focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-primary"
          @click.prevent="jump(idx)"
        >
          <span class="sr-only lg:hidden">{{ item.label }}</span>
          <span
            class="relative block rounded-full border-2 transition-all duration-300"
            :class="idx <= activeIndex
              ? 'h-2 w-2 border-primary bg-primary md:h-3 md:w-3'
              : 'h-2 w-2 border-surface-300 bg-[var(--bg-color,#f3efe0)] md:h-3 md:w-3 dark:border-surface-600 dark:bg-surface-900'"
            :style="idx === activeIndex ? { boxShadow: '0 0 0 4px rgb(16 185 129 / 0.2)' } : undefined"
          />
          <span
            class="hidden whitespace-nowrap rounded-full px-2.5 py-1 text-xs font-semibold transition-all duration-200 lg:inline-block"
            :class="idx === activeIndex
              ? 'bg-primary text-white shadow-sm'
              : 'pointer-events-none -translate-x-1 bg-white/90 text-surface-600 opacity-0 group-hover:translate-x-0 group-hover:opacity-100 dark:bg-surface-800 dark:text-surface-300'"
          >
            {{ item.label }}
          </span>
        </a>
      </li>
    </ol>
  </nav>
</template>
