<script setup lang="ts">
import type { LpFeature } from './LpFeatureDialog.vue'

const { t } = useI18n()

// slug が非 null のものは既存 /features/{slug} ページが実在する（team/calendar/chat/shift/forms/gallery/billing/matching）。
// slug が null のものはモーダルで説明のみ表示し、詳細リンクは出さない。
// scopeOut が true のものは先行リリースの範囲外機能（閉鎖中はチップごと隠す）。slug を持つものは /features/{slug} の
// 閉鎖状態でも判定されるが、slug を持たない範囲外機能（wallet・karte・village）は閉鎖キーそのもので判定する。
interface LpFeatureChip extends LpFeature {
  scopeOut?: boolean
}
const features: LpFeatureChip[] = [
  { key: 'team', icon: 'pi pi-users', slug: 'team' },
  { key: 'schedule', icon: 'pi pi-calendar', slug: 'calendar' },
  { key: 'reservation', icon: 'pi pi-bookmark', slug: null },
  { key: 'shift', icon: 'pi pi-clock', slug: 'shift', scopeOut: true },
  { key: 'chat', icon: 'pi pi-comments', slug: 'chat' },
  { key: 'timeline', icon: 'pi pi-hashtag', slug: null },
  { key: 'circulation', icon: 'pi pi-inbox', slug: null },
  { key: 'survey', icon: 'pi pi-chart-bar', slug: 'forms', scopeOut: true },
  { key: 'files', icon: 'pi pi-folder', slug: 'gallery' },
  { key: 'billing', icon: 'pi pi-credit-card', slug: 'billing', scopeOut: true },
  { key: 'matching', icon: 'pi pi-trophy', slug: 'matching', scopeOut: true },
  { key: 'safety', icon: 'pi pi-shield', slug: null },
  { key: 'qr', icon: 'pi pi-qrcode', slug: null },
  { key: 'wallet', icon: 'pi pi-wallet', slug: null, scopeOut: true },
  { key: 'karte', icon: 'pi pi-heart', slug: null, scopeOut: true },
  { key: 'village', icon: 'pi pi-map', slug: null, scopeOut: true },
]

// 閉鎖中・閉鎖状態が未取得のときは範囲外機能のチップを出さない（fail-closed。SSR でも起動時プラグインが状態を入れる）。
const { isRouteAvailable } = useRouteAvailability()
const scopeOpen = useExtendedScopeOpen()
const visibleFeatures = computed(() =>
  features.filter(
    (f) => (!f.scopeOut || scopeOpen.value) && (f.slug === null || isRouteAvailable(`/features/${f.slug}`)),
  ),
)

const dialogVisible = ref(false)
const selected = ref<LpFeature | null>(null)

function openFeature(f: LpFeature) {
  selected.value = f
  dialogVisible.value = true
}
</script>

<template>
  <section id="lp-features" aria-labelledby="lp-features-heading" class="scroll-mt-16 py-14 dark:bg-surface-900">
    <div class="mx-auto max-w-4xl px-4">
      <div class="mb-6 text-center">
        <LpSectionEyebrow :label="t('landing.v2.sections.features')" />
        <h2 id="lp-features-heading" class="text-2xl font-bold text-surface-900 dark:text-white md:text-3xl">
          <LpWrapText path="landing.v2.features.heading_segments" />
        </h2>
        <p class="mt-3 text-surface-500">
          <LpWrapText path="landing.v2.features.subheading_segments" />
        </p>
      </div>

      <div class="flex flex-wrap justify-center gap-2.5">
        <button
          v-for="f in visibleFeatures"
          :key="f.key"
          type="button"
          class="inline-flex items-center gap-2 rounded-full field-bordered bg-white px-4 py-2 text-sm font-medium text-surface-700 transition-all duration-200 hover:-translate-y-0.5 hover:border-primary/50 hover:text-primary hover:shadow-sm dark:bg-surface-800 dark:text-surface-200"
          @click="openFeature(f)"
        >
          <i :class="[f.icon, 'text-primary']" />
          {{ t(`landing.v2.features.items.${f.key}.title`) }}
        </button>
      </div>

      <!-- 料金の正直な説明 -->
      <p class="mt-6 text-center text-sm text-surface-500">
        <i class="pi pi-info-circle mr-1 text-xs" />
        <LpWrapText
          :path="scopeOpen ? 'landing.v2.features.pricing_note_segments' : 'landing.v2.features.pricing_note_closed_segments'"
        />
      </p>

      <!-- みんなで作っていく（成長中の正直な一言） -->
      <!-- 本文ブロックは中央揃えをやめ左揃えに（中央揃え＋和文で語中改行が起きるため） -->
      <div
        class="mx-auto mt-10 flex max-w-xl items-start gap-3 rounded-2xl border border-dashed border-primary/40 bg-primary/5 px-6 py-5 text-left"
      >
        <i class="pi pi-wrench mt-0.5 shrink-0 text-primary" />
        <div>
          <p class="text-sm font-semibold text-surface-800 dark:text-surface-100">
            {{ t('landing.v2.features.growing_title') }}
          </p>
          <p class="mt-1.5 text-sm leading-relaxed text-surface-500">
            <LpWrapText path="landing.v2.features.growing_note_segments" />
          </p>
        </div>
      </div>
    </div>

    <LpFeatureDialog v-model:visible="dialogVisible" :feature="selected" />
  </section>
</template>
