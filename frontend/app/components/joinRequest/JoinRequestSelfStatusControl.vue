<script setup lang="ts">
import type { JoinRequestUiStatus } from '~/composables/useJoinRequestApi'

/**
 * 「自分の参加申請」の状態表示と操作（申請・再試行・取消）。
 *
 * チーム・組織のヘッダー（TeamPageHeader / OrgPageHeader）が同じ表示を個別に持っていたため、
 * 取消（CMP-260909-1033）の追加に合わせて一本化した。
 *
 * - UNKNOWN / LOADING / ERROR は申請操作を無効化する（fail-close。Codex 検分 CMP-260901-1538 P1-1）。
 * - REJECTED / WITHDRAWN は「前回の結果」の参考表示で、再申請できる（BE は PENDING だけを重複扱いする）。
 * - PENDING では取消ができる。誤操作で順番を失わないよう、取消は「取り消す → 確認」の2段階にする。
 */
const props = defineProps<{
  status: JoinRequestUiStatus
  loading: boolean
  withdrawLoading?: boolean
}>()

const emit = defineEmits<{
  apply: []
  retry: []
  withdraw: []
}>()

const confirmingWithdraw = ref(false)

// 状態が変わったら（取消成功・別スコープへの遷移など）確認表示を閉じる。
watch(() => props.status, () => {
  confirmingWithdraw.value = false
})

function confirmWithdraw() {
  emit('withdraw')
}
</script>

<template>
  <span
    v-if="status === 'PENDING'"
    class="flex flex-wrap items-center gap-2 text-sm text-orange-500"
    data-testid="join-request-pending"
  >
    <i class="pi pi-clock" />{{ $t('joinRequest.pending') }}
    <template v-if="!confirmingWithdraw">
      <Button
        :label="$t('joinRequest.withdraw')"
        text
        size="small"
        severity="secondary"
        data-testid="join-request-withdraw-button"
        @click="confirmingWithdraw = true"
      />
    </template>
    <template v-else>
      <span class="text-gray-600" data-testid="join-request-withdraw-confirm">
        {{ $t('joinRequest.withdrawConfirm') }}
      </span>
      <Button
        :label="$t('joinRequest.withdrawAccept')"
        size="small"
        severity="danger"
        data-testid="join-request-withdraw-confirm-button"
        :loading="withdrawLoading"
        @click="confirmWithdraw"
      />
      <Button
        :label="$t('joinRequest.withdrawCancel')"
        text
        size="small"
        data-testid="join-request-withdraw-cancel-button"
        @click="confirmingWithdraw = false"
      />
    </template>
  </span>
  <span
    v-else-if="status === 'APPROVED'"
    class="flex items-center gap-2 text-sm text-green-600"
    data-testid="join-request-approved"
  >
    <i class="pi pi-check-circle" />{{ $t('joinRequest.approved') }}
  </span>
  <span
    v-else-if="status === 'ERROR'"
    class="flex items-center gap-2 text-sm text-red-500"
    data-testid="join-request-error"
  >
    <i class="pi pi-exclamation-triangle" />{{ $t('joinRequest.fetchError') }}
    <Button
      :label="$t('joinRequest.retry')"
      text
      size="small"
      data-testid="join-request-retry-button"
      @click="emit('retry')"
    />
  </span>
  <!--
    REJECTED・WITHDRAWN は「再申請不可」を意味しない。BE は既存の PENDING のみを
    重複扱いし、却下後・取消後の新規申請を許可している（JoinRequestService.java）。
    そのため前回の結果は表示しつつ、申請ボタンは NONE と同様に有効にする
    （Codex 検分第2巡 P1-1 是正）。
  -->
  <template v-else>
    <span
      v-if="status === 'REJECTED'"
      class="text-xs text-gray-500"
      data-testid="join-request-rejected"
    >
      {{ $t('joinRequest.rejected') }}
    </span>
    <span
      v-else-if="status === 'WITHDRAWN'"
      class="text-xs text-gray-500"
      data-testid="join-request-withdrawn"
    >
      {{ $t('joinRequest.withdrawn') }}
    </span>
    <Button
      :label="$t('joinRequest.apply')"
      icon="pi pi-user-plus"
      severity="secondary"
      outlined
      size="small"
      data-testid="join-request-apply-button"
      :disabled="status !== 'NONE' && status !== 'REJECTED' && status !== 'WITHDRAWN'"
      :loading="loading"
      @click="emit('apply')"
    />
  </template>
</template>
