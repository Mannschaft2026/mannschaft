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
defineProps<{
  /** 送信に失敗した理由（重複なし）。 */
  failures: AttachmentFailure[]
  /** 選んだが足さなかったファイル。 */
  rejections: AttachmentRejection[]
}>()

const { t } = useI18n()
</script>

<template>
  <!-- キーボードでもスクロールできるよう、フォーカスを受ける。 -->
  <div
    role="region"
    tabindex="0"
    :aria-label="t('circulation.notices_label')"
    data-testid="circulation-notices"
    class="flex max-h-[25vh] w-full min-w-0 flex-col gap-2 overflow-y-auto break-words border-t border-surface-200 pt-2 dark:border-surface-700 text-left text-sm text-red-600 focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary dark:text-red-400"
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
