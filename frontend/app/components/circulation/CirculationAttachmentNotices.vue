<script setup lang="ts">
import type {
  AttachmentFailure,
  AttachmentRejection,
} from '~/composables/circulation/useCirculationAttachmentUpload'

/**
 * 回覧の作成・詳細モーダルの案内（CMP-261227-0758）。
 *
 * <p>本文をスクロールしていても見えるよう、Dialog の footer（スクロール領域の外）に、操作ボタンより上に置く。
 * 長いときは高さを限って中をスクロールさせ、本文とボタンの場所を残す。画面ごとの案内は slot で先頭に入れる。</p>
 */
const props = defineProps<{
  /** slot に出している画面ごとの失敗の案内があるか。 */
  hasAlert?: boolean
  /** 画面ごとの失敗の案内の内容が変わったことを知るためのキー。 */
  alertKey?: string
  /** 送信に失敗した理由（重複なし）。 */
  failures: AttachmentFailure[]
  /** 選んだが足さなかったファイル。 */
  rejections: AttachmentRejection[]
}>()

const { t } = useI18n()

const region = ref<HTMLElement | null>(null)

// 高さの低い画面では案内も本文と一緒にスクロールするので、新しい失敗の案内は見える位置まで送る。
// 入力の不足（after の slot）は入力のたびに増減するので、対象にしない。
watch(
  () => [props.failures.join(), props.rejections, props.alertKey] as const,
  async () => {
    if (!props.hasAlert && props.failures.length === 0 && props.rejections.length === 0) return
    await nextTick()
    if (window.matchMedia('(max-height: 500px)').matches) region.value?.scrollIntoView({ block: 'nearest' })
  },
  { immediate: true },
)
</script>

<template>
  <!-- キーボードでもスクロールできるよう、フォーカスを受ける。 -->
  <div
    ref="region"
    role="region"
    tabindex="0"
    :aria-label="t('circulation.notices_label')"
    data-testid="circulation-notices"
    class="flex max-h-[25vh] [@media(max-height:500px)]:max-h-none [@media(max-height:500px)]:shrink-0 [@media(max-height:500px)]:overflow-visible w-full min-w-0 flex-col gap-2 overflow-y-auto break-words border-t border-surface-200 pt-2 dark:border-surface-700 text-left text-sm text-red-600 focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary dark:text-red-400"
  >
    <slot />
    <ul v-if="failures.length > 0" role="alert" data-testid="circulation-upload-failures">
      <li v-for="failure in failures" :key="failure">{{ t(`circulation.attachment.failure.${failure}`) }}</li>
    </ul>
    <ul v-if="rejections.length > 0" role="alert" class="flex flex-col gap-1" data-testid="circulation-attachment-rejections">
      <li v-for="(r, index) in rejections" :key="index" class="break-all">
        {{ t(`circulation.attachment.rejected.${r.reason}`, { name: r.name }) }}
      </li>
    </ul>
    <slot name="after" />
  </div>
</template>

<!-- Dialog は body へ移されるので scoped にしない。 -->
<style>
/* 高さの低い画面（横向きのスマホなど）では、本文と footer をまとめて1つのスクロールにする。見出しは残す。 */
@media (max-height: 500px) {
  .p-dialog.circulation-dialog {
    overflow-y: auto;
    scroll-padding-top: 5rem;
  }

  .p-dialog.circulation-dialog > .p-dialog-header {
    position: sticky;
    top: 0;
    z-index: 1;
    flex-shrink: 0;
    background: var(--p-dialog-background);
  }

  .p-dialog.circulation-dialog > .p-dialog-content {
    flex: none;
    overflow: visible;
  }

  .p-dialog.circulation-dialog > .p-dialog-footer {
    flex-shrink: 0;
  }

  /* 案内まで送るとき、すぐ下の操作ボタンも見えるようにする。 */
  .p-dialog.circulation-dialog [data-testid='circulation-notices'] {
    scroll-margin-bottom: 5rem;
  }
}
</style>
