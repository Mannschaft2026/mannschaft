<script setup lang="ts">
import { LP_CLOSED_VARIANT_FAQ_IDS } from '~/utils/lpUnderConstruction'

const { t } = useI18n()

const faqIds = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9]

// /pricing は閉鎖中は 404。閉鎖中・未取得は料金の文言を工事中の札付きで出し（リンクにしない）、
// 範囲外の機能に触れる FAQ（0 有料プラン・8 会費の代理支払い・9 到着/退場と不在アラート）は工事中の文言に差し替える（A4-5 T10）。
const { isRouteAvailable } = useRouteAvailability()
const scopeOpen = useExtendedScopeOpen()
function faqAnswerKey(id: number): string {
  return !scopeOpen.value && LP_CLOSED_VARIANT_FAQ_IDS.includes(id)
    ? `landing.v2.cta.faq.${id}.a_closed`
    : `landing.v2.cta.faq.${id}.a`
}
</script>

<template>
  <section id="lp-cta" aria-labelledby="lp-cta-heading" class="scroll-mt-16 pt-14 pb-20 dark:bg-surface-900">
    <div class="mx-auto max-w-2xl px-4 text-center">
      <LpSectionEyebrow :label="t('landing.v2.sections.cta')" />
      <h2 id="lp-cta-heading" class="text-3xl font-black text-surface-900 dark:text-white md:text-4xl">
        <LpWrapText path="landing.v2.cta.heading_segments" />
      </h2>
      <p class="mt-4 text-surface-600 dark:text-surface-300">
        <LpWrapText path="landing.v2.cta.subheading_segments" />
      </p>

      <div class="mt-8 flex flex-col items-center gap-2">
        <NuxtLink to="/register">
          <Button
            :label="t('landing.v2.cta.register')"
            icon="pi pi-arrow-right"
            icon-pos="right"
            size="large"
            class="px-10"
          />
        </NuxtLink>
        <p v-if="isRouteAvailable('/pricing')" class="text-sm text-surface-500">
          {{ t('landing.v2.cta.pricing_prompt') }}
          <NuxtLink to="/pricing" class="font-medium text-primary hover:underline">
            {{ t('landing.v2.cta.pricing_link') }}
          </NuxtLink>
        </p>
        <p v-else data-testid="lp-cta-pricing-under-construction" class="text-sm text-surface-500">
          {{ t('landing.v2.cta.pricing_prompt') }}
          <span aria-disabled="true" class="font-medium text-surface-400">{{ t('landing.v2.cta.pricing_link') }}</span>
          <UnderConstructionBadge class="ml-1" />
        </p>
      </div>

      <!-- FAQ（アコーディオン閉状態で10件・シンプルさは維持） -->
      <div class="mt-14 text-left">
        <h3 class="mb-4 text-center text-lg font-bold text-surface-800 dark:text-surface-100">
          {{ t('landing.v2.cta.faq_heading') }}
        </h3>
        <div class="space-y-2">
          <details
            v-for="id in faqIds"
            :key="id"
            class="group rounded-xl field-bordered bg-white px-4 py-3 dark:bg-surface-800"
          >
            <summary
              class="flex cursor-pointer list-none items-center justify-between gap-3 text-sm font-medium text-surface-800 dark:text-surface-100"
            >
              {{ t(`landing.v2.cta.faq.${id}.q`) }}
              <i class="pi pi-chevron-down shrink-0 text-xs text-surface-400 transition-transform duration-200 group-open:rotate-180" />
            </summary>
            <p class="mt-2.5 text-sm leading-relaxed text-surface-500">
              {{ t(faqAnswerKey(id)) }}
              <template v-if="id === 8">
                <i18n-t keypath="landing.v2.cta.faq.8.a_terms_note" tag="span" scope="global">
                  <template #link>
                    <NuxtLink to="/terms#terms-sec-4" class="font-medium text-primary hover:underline">
                      {{ t('landing.v2.cta.faq.8.a_terms_link') }}
                    </NuxtLink>
                  </template>
                </i18n-t>
              </template>
            </p>
          </details>
        </div>
      </div>

      <!-- 遊び心（レトロテーマへの匂わせ・発動処理は実装しない） -->
      <p class="mt-12 text-xs text-surface-400">
        {{ t('landing.v2.cta.retro_hint') }}
      </p>
    </div>
  </section>
</template>
