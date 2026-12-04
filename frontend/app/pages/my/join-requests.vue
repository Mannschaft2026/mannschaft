<script setup lang="ts">
import type { MyJoinRequestSummary } from '~/composables/useMyJoinRequests'

/**
 * 自分が出したチーム・組織への参加申請の一覧（CMP-260910-1118）。
 *
 * 申請した組織・チームの URL を覚えていなくても、ここから申請先・状態・申請日時を追え、
 * 申請先のページへ戻れる。PENDING の申請はここから取り消せる（CMP-260909-1033。誤操作で
 * 順番を失わないよう「取り消す → 確認」の2段階）。
 */
definePageMeta({ middleware: 'auth' })

const { requests, loading, error, withdrawingId, load, withdraw } = useMyJoinRequests()
const { formatDateTime } = useDatetime()

const confirmingId = ref<string | null>(null)

function scopeLink(item: MyJoinRequestSummary): string | null {
  if (!item.scopeSlug) return null
  return item.scopeType === 'TEAM' ? `/teams/${item.scopeSlug}` : `/organizations/${item.scopeSlug}`
}

function statusSeverity(status: MyJoinRequestSummary['status']): string {
  switch (status) {
    case 'PENDING': return 'warn'
    case 'APPROVED': return 'success'
    case 'REJECTED': return 'danger'
    default: return 'secondary'
  }
}

async function confirmWithdraw(item: MyJoinRequestSummary) {
  await withdraw(item)
  confirmingId.value = null
}
</script>

<template>
  <div class="mx-auto max-w-3xl" data-testid="my-join-requests">
    <PageHeader :title="$t('joinRequest.mine.title')" back-to="/my" />
    <p class="mb-4 text-sm text-surface-500">{{ $t('joinRequest.mine.description') }}</p>
    <PageLoading v-if="loading && requests.length === 0" size="40px" />
    <DashboardErrorState
      v-else-if="error"
      :error="error"
      :message="$t('joinRequest.mine.fetchError')"
      @retry="load"
    />
    <div v-else class="flex flex-col gap-3">
      <SectionCard
        v-for="item in requests"
        :key="item.id"
        :data-testid="`my-join-request-${item.id}`"
      >
        <div class="flex flex-wrap items-center justify-between gap-3">
          <div class="flex min-w-0 flex-wrap items-center gap-2">
            <Tag severity="secondary" :value="$t(`joinRequest.mine.scopeType.${item.scopeType}`)" />
            <NuxtLink
              v-if="scopeLink(item)"
              :to="scopeLink(item)!"
              class="min-h-11 inline-flex items-center font-semibold break-words text-primary"
              data-testid="my-join-request-scope-link"
            >
              {{ item.scopeName }}
            </NuxtLink>
            <span v-else class="font-semibold text-surface-500" data-testid="my-join-request-scope-unknown">
              {{ $t('joinRequest.mine.unknownScope') }}
            </span>
          </div>
          <Tag
            :severity="statusSeverity(item.status)"
            :value="$t(`joinRequest.mine.status.${item.status}`)"
            data-testid="my-join-request-status"
          />
        </div>
        <dl class="mt-3 grid gap-2 text-sm">
          <div>
            <dt class="text-surface-500">{{ $t('joinRequest.mine.submittedAt') }}</dt>
            <dd>{{ formatDateTime(item.createdAt) }}</dd>
          </div>
          <div v-if="item.status === 'WITHDRAWN' && item.withdrawnAt">
            <dt class="text-surface-500">{{ $t('joinRequest.mine.withdrawnAt') }}</dt>
            <dd>{{ formatDateTime(item.withdrawnAt) }}</dd>
          </div>
          <div v-else-if="item.reviewedAt">
            <dt class="text-surface-500">{{ $t('joinRequest.mine.reviewedAt') }}</dt>
            <dd>{{ formatDateTime(item.reviewedAt) }}</dd>
          </div>
        </dl>
        <div v-if="item.status === 'PENDING'" class="mt-3 flex flex-wrap items-center gap-2">
          <Button
            v-if="confirmingId !== item.id"
            :label="$t('joinRequest.withdraw')"
            severity="secondary"
            outlined
            size="small"
            data-testid="my-join-request-withdraw-button"
            @click="confirmingId = item.id ?? null"
          />
          <template v-else>
            <span class="text-sm text-surface-600">{{ $t('joinRequest.withdrawConfirm') }}</span>
            <Button
              :label="$t('joinRequest.withdrawAccept')"
              severity="danger"
              size="small"
              data-testid="my-join-request-withdraw-confirm-button"
              :loading="withdrawingId === item.id"
              @click="confirmWithdraw(item)"
            />
            <Button
              :label="$t('joinRequest.withdrawCancel')"
              text
              size="small"
              data-testid="my-join-request-withdraw-cancel-button"
              @click="confirmingId = null"
            />
          </template>
        </div>
      </SectionCard>
      <DashboardEmptyState
        v-if="requests.length === 0"
        icon="pi-user-plus"
        :message="$t('joinRequest.mine.empty')"
      />
    </div>
  </div>
</template>
