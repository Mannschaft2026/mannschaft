<script setup lang="ts">
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
  /** チーム／組織シェル配下の子ページからだけ true。主取得が 403/404 のとき共通の「見つかりません」表示へ置き換える（CMP-261125-1108）。シェル外の利用では false のまま */
  scopeNotFoundOnDenied?: boolean
  /** 限定公開（チーム GUESTS_AND_ABOVE・SUPPORTERS_AND_ABOVE、組織 PRIVATE）か。自動承認が効かない旨を出す（CMP-261010-1128）。 */
  restrictedVisibility?: boolean
}>()

const {
  autoApprove,
  settingsLoading,
  settingsSaving,
  supporters,
  supportersLoading,
  applicationsLoading,
  applicationsLoadingMore,
  applicationsError,
  retryApplications,
  hasMoreApplications,
  canBulkApprove,
  loadMoreApplications,
  selectedApplicationIds,
  bulkApproving,
  approveErrorKey,
  processingIds,
  pendingApplications,
  saveAutoApprove,
  approve,
  reject,
  bulkApprove,
  toggleSelectAll,
  toggleSelect,
  init,
} = useSupporterManagement(toRef(props, 'scopeType'), toRef(props, 'scopeId'), {
  scopeNotFoundOnDenied: props.scopeNotFoundOnDenied,
})

onMounted(init)
</script>

<template>
  <div class="space-y-6">
    <div class="rounded-lg border p-4">
      <h3 class="mb-3 font-semibold">{{ $t('scope_detail.supporters.approval_settings') }}</h3>
      <div v-if="settingsLoading" class="flex items-center gap-2 text-gray-500">
        <i class="pi pi-spin pi-spinner" />
        <span class="text-sm">{{ $t('button.loading') }}</span>
      </div>
      <div v-else class="flex items-center justify-between gap-3">
        <div>
          <p class="font-medium">{{ $t('facilityBooking.autoApprove') }}</p>
          <p class="text-sm text-gray-500">{{ $t('scope_detail.supporters.auto_approve_note') }}</p>
          <p
            v-if="restrictedVisibility"
            class="mt-1 text-sm text-amber-700 dark:text-amber-300"
            data-testid="supporter-auto-approve-restricted-note"
          >
            {{ $t('scope_settings.applications.autoApproveRestricted') }}
          </p>
        </div>
        <ToggleSwitch
          :model-value="autoApprove"
          :disabled="settingsSaving"
          @update:model-value="saveAutoApprove"
        />
      </div>
    </div>

    <div
      v-if="approveErrorKey"
      class="rounded-lg border border-red-300 bg-red-50 p-3 text-sm text-red-800 dark:border-red-700 dark:bg-red-900/30 dark:text-red-200"
      role="alert"
      data-testid="supporter-approve-error"
    >
      {{ $t(approveErrorKey) }}
    </div>

    <!-- 自動承認の設定に関係なく、PENDING が残っていれば出す（ON にした後に残った申請も処理できる）。
         取得に失敗して 0 件のときは「申請はありません」を出さず、上のエラーだけにする（失敗と正常な 0 件を区別） -->
    <div
      v-if="applicationsError"
      class="rounded-lg border border-amber-300 bg-amber-50 p-3 text-sm text-amber-800 dark:border-amber-700 dark:bg-amber-900/30 dark:text-amber-200"
      role="alert"
      data-testid="supporter-applications-error"
    >
      <p>{{ $t('scope_settings.applications.loadFailed') }}</p>
      <Button
        class="mt-2"
        size="small"
        outlined
        :label="$t('scope_settings.reloadRetry')"
        data-testid="supporter-applications-retry"
        @click="retryApplications"
      />
    </div>

    <SupporterApplicationList
      v-if="pendingApplications.length > 0 || (!autoApprove && !applicationsError)"
      :applications="pendingApplications"
      :selected-ids="selectedApplicationIds"
      :processing-ids="processingIds"
      :bulk-approving="bulkApproving"
      :loading="applicationsLoading"
      :can-bulk-approve="canBulkApprove"
      :has-more="hasMoreApplications"
      :loading-more="applicationsLoadingMore"
      @approve="approve"
      @reject="reject"
      @bulk-approve="bulkApprove"
      @toggle-select-all="toggleSelectAll"
      @toggle-select="toggleSelect"
      @load-more="loadMoreApplications"
    />

    <SupporterListGrid :supporters="supporters" :loading="supportersLoading" />
  </div>
</template>
