<script setup lang="ts">
import type { LpUseCase } from './LpUseCaseDialog.vue'

const { t } = useI18n()

// key=カードラベル(landing.v2.usecases.{key})かつ usecase_pages のキーと共通（アンダースコア区切り）。
// 詳細ページ /use-cases/{slug} は直リンク/SEO用に残すが、カードからはモーダルで開く（ページ遷移させない）。
const presets: LpUseCase[] = [
  { key: 'sports_team', icon: 'pi pi-flag', pageKey: 'sports_team' },
  { key: 'clinic', icon: 'pi pi-heart', pageKey: 'clinic' },
  { key: 'school', icon: 'pi pi-graduation-cap', pageKey: 'school' },
  { key: 'alumni', icon: 'pi pi-users', pageKey: 'alumni' },
  { key: 'salon', icon: 'pi pi-star', pageKey: 'salon' },
  { key: 'mansion', icon: 'pi pi-building', pageKey: 'mansion' },
  { key: 'neighborhood', icon: 'pi pi-home', pageKey: 'neighborhood' },
  { key: 'gym', icon: 'pi pi-bolt', pageKey: 'gym' },
  { key: 'restaurant', icon: 'pi pi-shopping-bag', pageKey: 'restaurant' },
  { key: 'circle', icon: 'pi pi-sparkles', pageKey: 'circle' },
]

// 範囲外機能が主の用途（clinic・salon・gym・restaurant・mansion）は /use-cases/{slug} が閉鎖されている。
// 閉鎖中・未取得は行を隠さず「工事中」の札付きで出し、押せなくする（モーダルも開かない。A4-5 T10）。
// 行はモーダルを開くだけで /use-cases へのリンクは出さない（直打ちは A4-1 のとおり 404）。
const { isRouteAvailable } = useRouteAvailability()
function underConstruction(p: LpUseCase): boolean {
  return !isRouteAvailable(`/use-cases/${p.pageKey}`)
}
const hasUnderConstruction = computed(() => presets.some((p) => underConstruction(p)))

// 業種名は単語の切れ目でだけ折り返す（狭いタイルで「マンション管理組／合」のように語中で切れるのを防ぐ）。
// Intl.Segmenter で語に分け、語ごとに inline-block で描画する。
// 1 語が枠より長いとき（de の「Eigentümergemeinschaft」など）だけは語中で折り返し、スマホの 2 列タイルからはみ出させない。
// 空白だけのセグメントは inline-block にすると幅 0 に潰れて語が連結するため、通常のテキストとして出す
// （語間の空白が残り、空白位置で折り返せる）。
interface WordPart {
  text: string
  isSpace: boolean
}
const { locale } = useI18n()
function words(text: string): WordPart[] {
  if (typeof Intl === 'undefined' || !('Segmenter' in Intl)) return [{ text, isSpace: false }]
  const seg = new Intl.Segmenter(locale.value, { granularity: 'word' })
  return Array.from(seg.segment(text), (s) => ({ text: s.segment, isSpace: /^\s+$/.test(s.segment) }))
}

const dialogVisible = ref(false)
const selected = ref<LpUseCase | null>(null)

function openUseCase(p: LpUseCase) {
  selected.value = p
  dialogVisible.value = true
}
</script>

<template>
  <!-- 他セクションと同じ地色にそろえ、横スクロールをやめて全業種を一度に見せるグリッドにする -->
  <section id="lp-usecases" aria-labelledby="lp-usecases-heading" class="scroll-mt-16 py-14 dark:bg-surface-900">
    <div class="mx-auto max-w-4xl px-4">
      <div class="mb-6 text-center">
        <LpSectionEyebrow :label="t('landing.v2.sections.usecases')" />
        <h2 id="lp-usecases-heading" class="text-2xl font-bold text-surface-900 dark:text-white md:text-3xl">
          <LpWrapText path="landing.v2.usecases.heading_segments" />
        </h2>
        <p class="mt-3 text-surface-500">
          <LpWrapText path="landing.v2.usecases.subheading_segments" />
        </p>
      </div>

      <!-- スマホ: 2列の横長タイル（アイコン左・名前右）／ md 以上: 5列×2段の縦長カード -->
      <ul class="grid grid-cols-2 gap-2.5 md:grid-cols-5 md:gap-3">
        <li v-for="p in presets" :key="p.key" class="min-w-0">
          <!-- 工事中: button にせず、フォーカスも受けない（押しても何も起きない） -->
          <div
            v-if="underConstruction(p)"
            aria-disabled="true"
            class="flex h-full w-full cursor-not-allowed items-center gap-2.5 rounded-2xl field-bordered bg-surface-50 px-2.5 py-2.5 text-left md:flex-col md:justify-center md:gap-2 md:px-4 md:py-5 md:text-center dark:bg-surface-800/60"
          >
            <span class="flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-surface-200/60 md:h-12 md:w-12 dark:bg-surface-700">
              <i :class="[p.icon, 'text-lg text-surface-400 md:text-xl']" />
            </span>
            <span class="flex min-w-0 flex-col items-start gap-1 md:items-center">
              <span class="min-w-0 max-w-full text-[13px] font-medium leading-snug text-surface-400 md:text-sm dark:text-surface-500">
                <template v-for="(w, i) in words(t(`landing.v2.usecases.${p.key}`))" :key="i">
                  <template v-if="w.isSpace">{{ ' ' }}</template>
                  <span v-else class="inline-block max-w-full [overflow-wrap:anywhere]">{{ w.text }}</span>
                </template>
              </span>
              <UnderConstructionBadge />
            </span>
          </div>
          <button
            v-else
            type="button"
            class="flex h-full w-full items-center gap-2.5 rounded-2xl field-bordered bg-white px-2.5 py-2.5 text-left transition-all duration-200 hover:-translate-y-0.5 hover:border-primary/50 hover:shadow-md md:flex-col md:justify-center md:gap-3 md:px-4 md:py-5 md:text-center dark:bg-surface-800"
            @click="openUseCase(p)"
          >
            <span class="flex h-9 w-9 shrink-0 items-center justify-center rounded-full bg-primary/10 md:h-12 md:w-12">
              <i :class="[p.icon, 'text-lg text-primary md:text-xl']" />
            </span>
            <span class="min-w-0 text-[13px] font-medium leading-snug text-surface-800 md:text-sm dark:text-surface-100">
              <template v-for="(w, i) in words(t(`landing.v2.usecases.${p.key}`))" :key="i">
                <template v-if="w.isSpace">{{ ' ' }}</template>
                <span v-else class="inline-block max-w-full [overflow-wrap:anywhere]">{{ w.text }}</span>
              </template>
            </span>
          </button>
        </li>
      </ul>
      <UnderConstructionNote v-if="hasUnderConstruction" />
    </div>

    <LpUseCaseDialog v-model:visible="dialogVisible" :use-case="selected" />
  </section>
</template>
