<script setup lang="ts">
import StripeOperationNotice from '~/components/payment/StripeOperationNotice.vue'
import { provideStripeOperationNotice } from '~/composables/useStripeOperationNotice'
import MaintenanceBanner from '~/components/maintenance/MaintenanceBanner.vue'
import MaintenanceGate from '~/components/maintenance/MaintenanceGate.vue'

const { pending: stripePending, delayed: stripeDelayed } = provideStripeOperationNotice()
// html[lang] をアクティブなロケールに追従させる。
// locale が変わるたびにリアクティブに更新されるため、
// リロード後・言語切替後ともに document.documentElement.lang が正しい値になる（AC-12 対応）。
const { locale } = useI18n()
useHead(() => ({
  htmlAttrs: { lang: locale.value },
}))
</script>

<template>
  <MaintenanceGate>
    <NuxtLayout>
      <ActiveIncidentBanner />
      <MaintenanceBanner />
      <NuxtPage />
    </NuxtLayout>
  </MaintenanceGate>
  <NavigationLoading />
  <div
    class="pointer-events-none fixed inset-x-3 bottom-3 z-[1101] mx-auto max-w-xl"
    role="status"
    aria-live="polite"
    aria-atomic="true"
  >
    <StripeOperationNotice v-if="stripePending" :phase="stripeDelayed ? 'delayed' : 'pending'" />
  </div>
  <Toast :pt="appToastPt">
    <template #message="{ message }">
      <AppToastMessage :message="message" />
    </template>
  </Toast>
  <ConfirmDialog />
  <ConfirmDialog
    group="team-archive"
    :pt="{ pcCloseButton: { root: { class: 'min-h-11 min-w-11' } } }"
  />
  <ConfirmDialog
    group="team-affiliation-remove"
    :pt="{ pcCloseButton: { root: { class: 'min-h-11 min-w-11' } } }"
  />
  <DynamicDialog />
  <ClientOnly>
    <ErrorReportDialog />
  </ClientOnly>
  <PaywallModal />
</template>

<style>
/* ツールチップ: 小さめの吹き出しスタイル（全体適用） */
.p-tooltip {
  animation-duration: 0.1s !important;
}
.p-tooltip .p-tooltip-text {
  background: white;
  color: #4b5563;
  font-size: 0.7rem;
  padding: 3px 8px;
  border: 1px solid #e5e7eb;
  box-shadow: 0 1px 4px 0 rgb(0 0 0 / 0.08);
  border-radius: 6px;
}
.p-tooltip.p-tooltip-bottom .p-tooltip-arrow {
  border-bottom-color: #e5e7eb;
}
/* ダークモード */
.p-dark .p-tooltip .p-tooltip-text {
  background: #1e293b;
  color: #cbd5e1;
  border-color: #334155;
}
.p-dark .p-tooltip.p-tooltip-bottom .p-tooltip-arrow {
  border-bottom-color: #334155;
}

/* secondary outlined ボタン: #f3efe0 クリーム背景での視認性確保（全ページ共通） */
.p-button-outlined.p-button-secondary {
  background: rgba(255, 255, 255, 0.5) !important;
}
.p-dark .p-button-outlined.p-button-secondary {
  background: rgba(255, 255, 255, 0.08) !important;
}

/* PrimeVue の既定幅（25rem）が狭い画面からはみ出さないようにする。 */
@media screen and (max-width: 640px) {
  .p-toast {
    right: 1rem !important;
    left: 1rem !important;
    width: calc(100vw - 2rem) !important;
  }
}
</style>
