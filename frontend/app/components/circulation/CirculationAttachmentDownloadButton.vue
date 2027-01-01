<script setup lang="ts">
import type { CirculationAttachment } from '~/types/circulation'

/** 回覧添付 1 件の保存ボタン。長いファイル名は折り返す。属性（data-testid 等）は button に付く。 */
const props = defineProps<{
  attachment: CirculationAttachment
  /** 保存用 URL を取得中。 */
  loading: boolean
}>()

const emit = defineEmits<{
  download: []
}>()

const { t } = useI18n()

const name = computed(
  () => props.attachment.originalFilename?.trim() || t('circulation.detail.attachment.unnamed'),
)
</script>

<template>
  <!-- 処理中も disabled にしない（キーボードのフォーカスを失わせない）。二重呼び出しは保存処理側で止める。 -->
  <button
    type="button"
    :aria-label="t(loading ? 'circulation.detail.attachment.preparing_label' : 'circulation.detail.attachment.download_label', { name })"
    :aria-busy="loading"
    :aria-disabled="loading"
    class="flex min-h-11 w-full min-w-0 items-center gap-2 rounded-lg border border-surface-200 px-3 py-2 text-left text-sm hover:border-primary-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary aria-disabled:cursor-wait"
    @click="emit('download')"
  >
    <i class="pi pi-paperclip shrink-0 text-surface-400" aria-hidden="true" />
    <span class="min-w-0 flex-1 break-all">{{ name }}</span>
    <span v-if="loading" class="flex shrink-0 items-center gap-1 text-xs text-surface-500">
      <i class="pi pi-spin pi-spinner" aria-hidden="true" />
      {{ t('circulation.detail.attachment.preparing') }}
    </span>
    <i v-else class="pi pi-download shrink-0 text-surface-400" aria-hidden="true" />
  </button>
</template>
