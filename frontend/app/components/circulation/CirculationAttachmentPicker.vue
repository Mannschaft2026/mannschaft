<script setup lang="ts">
import {
  CIRCULATION_ATTACHMENT_ACCEPT,
  type AttachmentRejection,
  type AttachmentUploadItem,
} from '~/composables/circulation/useCirculationAttachmentUpload'

/** 回覧の添付の選択・取り外し・送信状況（CMP-261227-0758）。作成・詳細の両モーダルで使う。 */
const props = defineProps<{
  items: AttachmentUploadItem[]
  rejections: AttachmentRejection[]
  uploading: boolean
  /** ファイルを足せるか。 */
  canAdd: boolean
  /** 選んだファイルを外せるか。 */
  canRemove: boolean
}>()

const emit = defineEmits<{
  add: [files: File[]]
  remove: [key: number]
}>()

const { t } = useI18n()
const input = ref<HTMLInputElement | null>(null)
const picker = ref<HTMLButtonElement | null>(null)

const doneCount = computed(() => props.items.filter((i) => i.status === 'registered').length)

function onChange(event: Event) {
  const target = event.target as HTMLInputElement
  const files = Array.from(target.files ?? [])
  // 同じファイルを外して選び直せるようにする。
  target.value = ''
  if (files.length > 0) emit('add', files)
}

function removeItem(key: number) {
  emit('remove', key)
  // 外したボタンは消えるので、フォーカスを追加ボタンへ戻す。
  picker.value?.focus()
}

function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`
}
</script>

<template>
  <div class="flex flex-col gap-2">
    <div v-if="canAdd" class="flex flex-col items-start gap-1">
      <button
        ref="picker"
        type="button"
        data-testid="circulation-attachment-pick"
        class="flex min-h-11 items-center gap-2 rounded-lg border border-surface-300 px-3 py-2 text-sm hover:border-primary-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary"
        @click="input?.click()"
      >
        <i class="pi pi-paperclip" aria-hidden="true" />
        {{ t('circulation.attachment.add') }}
      </button>
      <input
        ref="input"
        type="file"
        multiple
        class="hidden"
        data-testid="circulation-attachment-input"
        :accept="CIRCULATION_ATTACHMENT_ACCEPT"
        :aria-label="t('circulation.attachment.add')"
        @change="onChange"
      >
      <p class="text-xs text-surface-400">{{ t('circulation.attachment.hint') }}</p>
    </div>

    <ul v-if="rejections.length > 0" role="alert" class="flex flex-col gap-1 text-xs text-red-600">
      <li v-for="(r, index) in rejections" :key="index" class="break-all">
        {{ t(`circulation.attachment.rejected.${r.reason}`, { name: r.name }) }}
      </li>
    </ul>

    <ul v-if="items.length > 0" class="flex flex-col gap-1">
      <li
        v-for="item in items"
        :key="item.key"
        :data-testid="`circulation-upload-item-${item.key}`"
        class="flex min-w-0 items-center gap-2 rounded-lg border border-surface-200 px-3 py-2 text-sm"
      >
        <span class="min-w-0 flex-1">
          <span class="block break-all">{{ item.file.name }}</span>
          <span class="block text-xs" :class="item.status === 'failed' ? 'text-red-600' : 'text-surface-400'">
            {{ formatSize(item.file.size) }}
            ・
            {{ item.status === 'failed' && item.failure
              ? t(`circulation.attachment.failure.${item.failure}`)
              : t(`circulation.attachment.state.${item.status}`) }}
          </span>
        </span>
        <i v-if="item.status === 'uploading'" class="pi pi-spin pi-spinner" aria-hidden="true" />
        <button
          v-if="canRemove && item.status !== 'uploading' && item.status !== 'registered'"
          type="button"
          :data-testid="`circulation-upload-remove-${item.key}`"
          class="min-h-11 min-w-11 rounded focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary"
          :aria-label="t('circulation.attachment.remove_label', { name: item.file.name })"
          @click="removeItem(item.key)"
        >
          <i class="pi pi-times" aria-hidden="true" />
        </button>
      </li>
    </ul>

    <p role="status" aria-live="polite" class="text-xs text-surface-500">
      {{ uploading ? t('circulation.attachment.progress', { done: doneCount, total: items.length }) : '' }}
    </p>
  </div>
</template>
