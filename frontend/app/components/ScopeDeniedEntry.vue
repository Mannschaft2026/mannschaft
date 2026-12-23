<script setup lang="ts">
/**
 * チーム・組織の詳細が拒否されたときの本文（CMP-261010-1128 AC-1128-30）。
 * サポーターの入口カード・承認待ちの取消カード・従来の「見つかりません」を出し分ける。
 * 判定は useSupporterEntry。閉鎖中・未ログインは API を呼ばず「見つかりません」。
 */
import ScopeNotFound from '~/components/ScopeNotFound.vue'
import SupporterEntryCard from '~/components/supporter/SupporterEntryCard.vue'
import SupporterPendingCancelCard from '~/components/supporter/SupporterPendingCancelCard.vue'
import { TEAM_ACCESS_GATE_RELOAD } from '~/composables/useTeamAccessGate'
import { useSupporterEntry, type SupporterEntryScopeType } from '~/composables/useSupporterEntry'

const props = defineProps<{
  scopeType: SupporterEntryScopeType
  slug: string
  /** 親の childNotFound 経由（詳細の拒否が未確定）のときだけ true。先に詳細を 1 回取る。 */
  verifyDetail?: boolean
}>()

const emit = defineEmits<{ approved: [] }>()

/** 子ページ自身のゲート（useTeamAccessGate）配下なら、承認されたときにゲートを取り直す。 */
const reloadGate = inject(TEAM_ACCESS_GATE_RELOAD, null)

const { view, name, followStatus, submitting, messageKey, errorKey, load, apply, cancel, refresh } = useSupporterEntry({
  scopeType: () => props.scopeType,
  slug: () => props.slug,
  verifyDetail: props.verifyDetail,
})

let unmounted = false
onBeforeUnmount(() => { unmounted = true })

async function onApproved() {
  emit('approved')
  if (reloadGate) void reloadGate()
  if (!props.verifyDetail) return
  // 親の処理後もこの部品が残る（対象ルートがまだ拒否されている）なら、詳細を判定し直す
  await nextTick()
  if (!unmounted) await load()
}

async function onApply() {
  if (await apply()) await onApproved()
}

async function onRefresh() {
  if (await refresh()) await onApproved()
}
</script>

<template>
  <div>
    <div v-if="view === 'loading'" class="flex justify-center py-12">
      <LoadingBounce />
    </div>
    <SupporterEntryCard
      v-else-if="view === 'entry'"
      :name="name"
      :follow-status="followStatus"
      :submitting="submitting"
      :message-key="messageKey"
      @apply="onApply"
      @cancel="cancel"
      @refresh="onRefresh"
    />
    <SupporterPendingCancelCard
      v-else-if="view === 'pendingCancel'"
      :submitting="submitting"
      :message-key="messageKey"
      @cancel="cancel"
    />
    <div
      v-else-if="view === 'error'"
      class="mx-auto max-w-2xl p-6 text-center"
      role="alert"
      data-testid="scope-denied-entry-error"
    >
      <p class="text-sm text-surface-700 dark:text-surface-200">
        {{ $t(errorKey ?? 'common.supporterEntry.loadFailed') }}
      </p>
      <Button
        class="mt-3 min-h-11"
        outlined
        :label="$t('common.supporterEntry.retry')"
        data-testid="scope-denied-entry-retry"
        @click="load"
      />
    </div>
    <ScopeNotFound v-else />

    <!-- カードの下の戻り導線（「見つかりません」は自前で持つ） -->
    <div v-if="view === 'entry' || view === 'pendingCancel'" class="text-center">
      <NuxtLink to="/dashboard" class="inline-flex min-h-11 items-center text-primary-600 hover:underline">
        <i class="pi pi-arrow-left mr-1" aria-hidden="true" />
        {{ $t('common.scopeShell.back_to_dashboard') }}
      </NuxtLink>
    </div>
  </div>
</template>
