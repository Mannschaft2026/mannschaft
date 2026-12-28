<script setup lang="ts">
import type { ApplicationItem } from '~/composables/useSupporterManagement'
import { BULK_APPROVE_MAX } from '~/composables/useSupporterManagement'

const props = defineProps<{
  applications: ApplicationItem[]
  selectedIds: number[]
  processingIds: number[]
  bulkApproving: boolean
  loading: boolean
  /** 一括承認を押せるか（選択が 1〜100 件）。省略時は選択があれば押せる（従来どおり）。 */
  canBulkApprove?: boolean
  /** 次のページ（PENDING）が残っているか。 */
  hasMore?: boolean
  loadingMore?: boolean
}>()

const emit = defineEmits<{
  approve: [id: number]
  reject: [id: number]
  bulkApprove: []
  toggleSelectAll: []
  toggleSelect: [id: number]
  loadMore: []
}>()

/** 全選択の対象は、処理中を除いた先頭 100 件まで（一括承認の上限）。composable の toggleSelectAll と同じ条件。 */
const selectableIds = computed(() => props.applications
  .filter(a => !props.processingIds.includes(a.id))
  .slice(0, BULK_APPROVE_MAX)
  .map(a => a.id))
const allSelected = computed(() =>
  selectableIds.value.length > 0 && selectableIds.value.every(id => props.selectedIds.includes(id)))
const bulkDisabled = computed(() => !(props.canBulkApprove ?? props.selectedIds.length > 0))
const overBulkLimit = computed(() => props.selectedIds.length > BULK_APPROVE_MAX)

const { formatDate } = useDatetime()
</script>

<template>
  <div class="rounded-lg border p-4">
    <div class="mb-3 flex flex-wrap items-center justify-between gap-2">
      <h3 class="font-semibold">
        {{ $t('scope_detail.supporters.pending_title') }}
        <Badge
          v-if="applications.length > 0"
          :value="applications.length"
          severity="warn"
          class="ml-2"
        />
      </h3>
      <Button
        v-if="applications.length > 0"
        :label="$t('scope_detail.supporters.bulk_approve')"
        icon="pi pi-check-circle"
        size="small"
        :disabled="bulkDisabled"
        :loading="bulkApproving"
        data-testid="supporter-bulk-approve"
        @click="emit('bulkApprove')"
      />
    </div>

    <div v-if="loading" class="flex justify-center py-6">
      <LoadingBounce />
    </div>
    <div
      v-else-if="applications.length === 0"
      class="rounded-lg border border-dashed border-gray-300 py-8 text-center text-sm text-gray-500"
    >
      <i class="pi pi-inbox mb-2 text-2xl" />
      <p>{{ $t('scope_detail.supporters.pending_empty') }}</p>
    </div>
    <div v-else class="space-y-2">
      <div class="flex items-center gap-2 border-b pb-2">
        <Checkbox
          :model-value="allSelected"
          binary
          :disabled="bulkApproving"
          @change="emit('toggleSelectAll')"
        />
        <span class="text-sm text-gray-500">{{ $t('scope_detail.supporters.select_all', { count: applications.length }) }}</span>
        <span
          v-if="applications.length > BULK_APPROVE_MAX || overBulkLimit"
          class="text-xs text-amber-700 dark:text-amber-300"
          data-testid="supporter-bulk-limit-notice"
        >
          {{ $t('scope_settings.applications.bulkLimit', { max: BULK_APPROVE_MAX }) }}
        </span>
      </div>
      <div
        v-for="app in applications"
        :key="app.id"
        class="flex flex-wrap items-center gap-3 rounded-lg border p-3"
      >
        <Checkbox
          :model-value="selectedIds.includes(app.id)"
          binary
          :disabled="bulkApproving || processingIds.includes(app.id)"
          @change="emit('toggleSelect', app.id)"
        />
        <Avatar
          :image="app.avatarUrl ?? undefined"
          :label="app.avatarUrl ? undefined : app.fullName.charAt(0)"
          shape="circle"
          size="normal"
        />
        <div class="min-w-32 flex-1">
          <p class="font-medium">{{ app.fullName }}</p>
          <p v-if="app.message" class="truncate text-sm text-gray-500">{{ app.message }}</p>
          <p class="text-xs text-gray-400">{{ $t('scope_detail.supporters.applied_on', { date: formatDate(app.createdAt) }) }}</p>
        </div>
        <div class="ml-auto flex shrink-0 gap-2">
          <Button
            :label="$t('joinRequest.admin.approve')"
            icon="pi pi-check"
            size="small"
            severity="success"
            :loading="processingIds.includes(app.id)"
            :disabled="bulkApproving || processingIds.includes(app.id)"
            @click="emit('approve', app.id)"
          />
          <Button
            :label="$t('joinRequest.admin.reject')"
            icon="pi pi-times"
            size="small"
            severity="danger"
            outlined
            :loading="processingIds.includes(app.id)"
            :disabled="bulkApproving || processingIds.includes(app.id)"
            @click="emit('reject', app.id)"
          />
        </div>
      </div>
      <div v-if="hasMore" class="flex justify-center pt-2">
        <Button
          :label="$t('scope_settings.applications.loadMore')"
          size="small"
          outlined
          :loading="loadingMore"
          data-testid="supporter-applications-load-more"
          @click="emit('loadMore')"
        />
      </div>
    </div>
  </div>
</template>
