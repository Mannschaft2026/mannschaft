<script setup lang="ts">
/**
 * LP v2: 画面の横に出す「いまどこにいるか」ナビ（スクロールスパイ）。
 *
 * セクションごとの点と、進んだ分だけ伸びる線で現在地を示す。点を押すとそのセクションへ移動する。
 * md 以上は現在地のラベルを常に出し（他はホバーで表示）、スマホは点だけの細いレールにする。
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
const progress = computed(() => (items.value.length > 1 ? activeIndex.value / (items.value.length - 1) : 0))

let observer: IntersectionObserver | null = null

onMounted(() => {
  // 画面の縦中央の帯に入ったセクションを現在地とする
  observer = new IntersectionObserver(
    (entries) => {
      for (const entry of entries) {
        if (!entry.isIntersecting) continue
        const idx = items.value.findIndex((i) => i.id === entry.target.id)
        if (idx >= 0) activeIndex.value = idx
      }
    },
    { rootMargin: '-45% 0px -50% 0px' },
  )
  for (const item of items.value) {
    const el = document.getElementById(item.id)
    if (el) observer.observe(el)
  }
})

onBeforeUnmount(() => observer?.disconnect())

// 固定ヘッダー（h-16）の下に見出しが来るようにずらしてスクロールする
const HEADER_OFFSET = 64

function jump(id: string) {
  const el = document.getElementById(id)
  if (!el) return
  const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  const top = el.getBoundingClientRect().top + window.scrollY - HEADER_OFFSET
  window.scrollTo({ top, behavior: reduce ? 'auto' : 'smooth' })
}
</script>

<template>
  <nav
    :aria-label="t('landing.v2.sections.nav_label')"
    class="fixed right-1.5 top-1/2 z-40 -translate-y-1/2 md:right-6"
  >
    <ol class="relative flex flex-col gap-4 md:gap-5">
      <!-- レール（背景）と進んだ分の線 -->
      <span
        aria-hidden="true"
        class="absolute bottom-1 right-[3px] top-1 w-0.5 rounded-full bg-surface-300/70 md:right-[5px] dark:bg-surface-600"
      />
      <span
        aria-hidden="true"
        class="absolute right-[3px] top-1 w-0.5 origin-top rounded-full bg-primary transition-[height] duration-500 ease-out md:right-[5px] motion-reduce:transition-none"
        :style="{ height: `calc((100% - 0.5rem) * ${progress})` }"
      />
      <li v-for="(item, idx) in items" :key="item.id" class="group relative flex items-center justify-end">
        <a
          :href="`#${item.id}`"
          :aria-current="idx === activeIndex ? 'location' : undefined"
          class="flex items-center gap-3 rounded-full focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-primary"
          @click.prevent="jump(item.id)"
        >
          <span
            class="hidden whitespace-nowrap rounded-full px-2.5 py-1 text-xs font-semibold transition-all duration-200 md:inline-block"
            :class="idx === activeIndex
              ? 'bg-primary text-white shadow-sm'
              : 'pointer-events-none translate-x-1 bg-white/90 text-surface-600 opacity-0 group-hover:translate-x-0 group-hover:opacity-100 dark:bg-surface-800 dark:text-surface-300'"
          >
            {{ item.label }}
          </span>
          <span class="sr-only md:hidden">{{ item.label }}</span>
          <span
            class="relative block rounded-full border-2 transition-all duration-300"
            :class="idx <= activeIndex
              ? 'h-2 w-2 border-primary bg-primary md:h-3 md:w-3'
              : 'h-2 w-2 border-surface-300 bg-[var(--bg-color,#f3efe0)] md:h-3 md:w-3 dark:border-surface-600 dark:bg-surface-900'"
            :style="idx === activeIndex ? { boxShadow: '0 0 0 4px rgb(16 185 129 / 0.2)' } : undefined"
          />
        </a>
      </li>
    </ol>
  </nav>
</template>
