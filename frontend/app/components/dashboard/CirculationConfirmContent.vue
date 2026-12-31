<script setup lang="ts">
import CirculationAttachmentDownloadButton from '~/components/circulation/CirculationAttachmentDownloadButton.vue'
import type { CirculationAttachment, CirculationDocumentDetail } from '~/types/circulation'
import type { CirculationActionItem } from '~/types/dashboard-scope'

/** 回覧の確認モーダルの内容（題名・回覧日・状態の案内・本文・添付・取得の失敗）。 */
const props = defineProps<{
  item: CirculationActionItem
  detail: CirculationDocumentDetail | null
  attachments: CirculationAttachment[] | null
  notFound: boolean
  stateMessage: string | null
  detailLoading: boolean
  attachmentsLoading: boolean
  recipientsLoading: boolean
  detailFailed: boolean
  attachmentsFailed: boolean
  recipientsFailed: boolean
  isDownloading: (attachmentId: number) => boolean
}>()

const emit = defineEmits<{
  retry: []
  download: [attachment: CirculationAttachment]
}>()

const { formatDate } = useDatetime()

// 回覧日と締切は本体の値（要対応の集計 API の circulatedAt / deadline と同じ作成日時と dueDate）を出す。
// 本体を読むまでは入口から受け取った値を使う（入口によっては空）。
const circulatedAt = computed(() => (props.detail ? props.detail.createdAt : props.item.circulatedAt))
const deadline = computed(() => (props.detail ? props.detail.dueDate : props.item.deadline))

const contentLoading = computed(
  () => props.detailLoading || props.attachmentsLoading || props.recipientsLoading,
)
</script>

<template>
  <div class="space-y-3">
    <div>
      <p class="text-sm font-semibold text-surface-900 [overflow-wrap:anywhere] dark:text-surface-0">
        {{ item.title }}
      </p>
    </div>

    <div v-if="!notFound" class="flex flex-wrap gap-x-3 gap-y-1 text-xs text-surface-500 dark:text-surface-400">
      <span v-if="circulatedAt">
        <i class="pi pi-calendar mr-1" />
        {{ $t('swipeWidgets.actionRequired.circulationModal.circulatedAt') }}:
        {{ formatDate(circulatedAt) }}
      </span>
      <span v-if="deadline">
        <i class="pi pi-clock mr-1" />
        {{ $t('swipeWidgets.actionRequired.circulationModal.deadline') }}:
        {{ formatDate(deadline) }}
      </span>
      <span
        v-if="attachments && attachments.length > 0"
        data-testid="circulation-confirm-attachment-count"
        class="font-medium"
      >
        <i class="pi pi-paperclip mr-1" aria-hidden="true" />
        {{ $t('swipeWidgets.actionRequired.circulationModal.attachmentCount', { count: attachments.length }) }}
      </span>
    </div>

    <p
      v-if="notFound"
      data-testid="circulation-confirm-not-found"
      role="alert"
      class="py-6 text-center text-sm text-surface-600 dark:text-surface-300"
    >
      {{ $t('circulation.detail.not_found') }}
    </p>

    <p
      v-if="stateMessage"
      data-testid="circulation-confirm-state"
      role="status"
      class="rounded border border-amber-200 bg-amber-50 p-3 text-sm text-amber-700 dark:border-amber-800 dark:bg-amber-900/20 dark:text-amber-300"
    >
      {{ stateMessage }}
    </p>

    <div
      v-if="detailFailed"
      role="alert"
      class="flex flex-wrap items-center gap-2 text-sm text-red-600 dark:text-red-300"
    >
      <span data-testid="circulation-confirm-error">{{ $t('circulation.detail.load_failed') }}</span>
      <Button
        data-testid="circulation-confirm-retry"
        :label="$t('circulation.detail.attachment.retry')"
        :loading="detailLoading"
        text
        class="min-h-11"
        @click="emit('retry')"
      />
    </div>

    <div
      v-if="detail?.body"
      data-testid="circulation-confirm-body"
      class="whitespace-pre-wrap rounded-lg bg-surface-50 p-3 text-sm text-surface-900 [overflow-wrap:anywhere] dark:bg-surface-800 dark:text-surface-0"
    >
      {{ detail.body }}
    </div>

    <div v-if="attachments && attachments.length > 0" data-testid="circulation-confirm-attachments">
      <h3 class="mb-2 text-sm font-semibold">{{ $t('circulation.detail.attachments') }}</h3>
      <ul class="flex flex-col gap-1">
        <li v-for="a in attachments" :key="a.id">
          <CirculationAttachmentDownloadButton
            :data-testid="`circulation-confirm-attachment-${a.id}`"
            :attachment="a"
            :loading="isDownloading(a.id)"
            @download="emit('download', a)"
          />
        </li>
      </ul>
    </div>

    <div
      v-if="!notFound && (attachmentsFailed || recipientsFailed)"
      role="alert"
      class="flex flex-wrap items-center gap-2 text-sm text-red-600 dark:text-red-300"
    >
      <span v-if="attachmentsFailed" data-testid="circulation-confirm-attachments-error">
        {{ $t('circulation.detail.attachment.list_failed') }}
      </span>
      <span v-if="recipientsFailed" data-testid="circulation-confirm-recipients-error">
        {{ $t('swipeWidgets.actionRequired.circulationModal.recipientsLoadError') }}
      </span>
      <Button
        data-testid="circulation-confirm-retry"
        :label="$t('circulation.detail.attachment.retry')"
        :loading="attachmentsLoading || recipientsLoading"
        text
        class="min-h-11"
        @click="emit('retry')"
      />
    </div>

    <div
      v-if="contentLoading"
      data-testid="circulation-confirm-loading"
      role="status"
      class="flex justify-center py-2"
    >
      <LoadingBounce />
      <span class="sr-only">{{ $t('swipeWidgets.actionRequired.circulationModal.loading') }}</span>
    </div>
  </div>
</template>
