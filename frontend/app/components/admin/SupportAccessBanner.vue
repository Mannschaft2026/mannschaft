<script setup lang="ts">
import Button from 'primevue/button'
import { installSupportAccessReadOnlyGuard, setSupportAccessReadOnlyClass } from '~/composables/useSupportAccessReadOnlyGuard'
import { returnToSupportAccessOperatorView, useSupportAccessEndViewing } from '~/composables/useSupportAccessEndViewing'

/**
 * F10.9 サポート閲覧中バナー（戦役Z-B）。旧・管理者変身のバナーを置き換える。
 * 対象者・残り時間・「閲覧のみ」・終了ボタンを画面最上部に固定表示する。
 * 閲覧が終わった（終了ボタン・期限切れ・取消）ら、本人データを持たない画面へ全読み込みで戻す。
 *
 * 帯の高さは --app-top-inset として html に入れ、AppShell がヘッダーと本体をその分だけ下げる
 * （帯がヘッダーを覆い隠さない。アリシゼーション ALIC-2）。帯は折り返すと高さが変わるため実測して追従する。
 */
const store = useSupportAccessStore()
const { t } = useI18n()
const notification = useNotification()
const { endViewing } = useSupportAccessEndViewing()

const TOP_INSET_PROPERTY = '--app-top-inset'

const remaining = computed(() => {
  const total = Math.max(0, store.remainingSeconds)
  return { hours: Math.floor(total / 3600), minutes: Math.floor((total % 3600) / 60) }
})

// 閲覧のみの共通の仕組み（useSupportAccessReadOnlyGuard）: 閲覧中は html にクラスを付けて保存系の操作
// （送信ボタン・フォーム内とダイアログ下部の主ボタン）を無効に見せ（main.css）、クリック・Enter での送信も捕捉段階で止める。
// 書込は BE が SUPPORT_ACCESS_003 で必ず拒否する。ここは壊れたように見せないための表示と操作の抑止。
let uninstallGuard: (() => void) | null = null
watchEffect(() => {
  if (import.meta.client) setSupportAccessReadOnlyClass(store.isActive)
})

// 帯の高さを --app-top-inset に入れる（帯が無いときは消して 0 に戻す）
const bannerEl = ref<HTMLElement | null>(null)
let resizeObserver: ResizeObserver | null = null
function applyTopInset(el: HTMLElement | null) {
  if (!import.meta.client) return
  const root = document.documentElement
  if (el) root.style.setProperty(TOP_INSET_PROPERTY, `${Math.ceil(el.getBoundingClientRect().height)}px`)
  else root.style.removeProperty(TOP_INSET_PROPERTY)
}
watch(bannerEl, (el) => {
  resizeObserver?.disconnect()
  resizeObserver = null
  applyTopInset(el)
  if (el && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => applyTopInset(el))
    resizeObserver.observe(el)
  }
}, { flush: 'post' })

onMounted(() => {
  uninstallGuard = installSupportAccessReadOnlyGuard(
    () => store.isActive,
    () => notification.info(t('supportAccess.banner.readOnly')),
  )
})
onBeforeUnmount(() => {
  uninstallGuard?.()
  uninstallGuard = null
  resizeObserver?.disconnect()
  resizeObserver = null
  applyTopInset(null)
  if (import.meta.client) setSupportAccessReadOnlyClass(false)
})

// 終了ボタン以外（期限切れ・BE 側の取消）で閲覧中でなくなったときも、同じ画面へ戻る。
watch(
  () => store.isActive,
  (active, wasActive) => {
    if (wasActive && !active && !store.ending) {
      notification.info(t('supportAccess.banner.expired'))
      setTimeout(returnToSupportAccessOperatorView, 1500)
    }
  },
)
</script>

<template>
  <Teleport to="body">
    <div
      v-if="store.isActive"
      ref="bannerEl"
      class="fixed top-0 left-0 right-0 z-[9999] flex flex-wrap items-center justify-between gap-2 bg-orange-500 px-4 py-2 text-white shadow-md"
      role="status"
      data-testid="support-access-banner"
      data-keep-above-overlay
    >
      <div class="flex flex-wrap items-center gap-x-3 gap-y-1">
        <i class="pi pi-eye text-white" />
        <span class="text-sm font-semibold">
          {{ t('supportAccess.banner.viewing', { name: store.targetDisplayName }) }}
        </span>
        <span class="rounded bg-white/20 px-2 py-0.5 text-xs font-semibold">
          {{ t('supportAccess.banner.readOnly') }}
        </span>
        <span class="text-xs">
          {{ t('supportAccess.banner.remaining', { hours: remaining.hours, minutes: remaining.minutes }) }}
        </span>
      </div>
      <Button
        :label="t('supportAccess.banner.end')"
        icon="pi pi-times"
        text
        size="small"
        class="text-white hover:text-orange-100"
        :loading="store.ending"
        data-testid="support-access-banner-end"
        data-support-access-allow
        @click="endViewing"
      />
    </div>
  </Teleport>
</template>
