<script setup lang="ts">
/**
 * チーム・組織の詳細が拒否されたときの本文（CMP-261010-1128 AC-1128-30）。
 * サポーターの入口カード・承認待ちの取消カード・従来の「見つかりません」を出し分ける。
 * 判定は useSupporterEntry。閉鎖中・未ログインは API を呼ばず「見つかりません」。
 */
import ScopeNotFound from '~/components/ScopeNotFound.vue'
import SupporterEntryCard from '~/components/supporter/SupporterEntryCard.vue'
import SupporterPendingCancelCard from '~/components/supporter/SupporterPendingCancelCard.vue'
import { SCOPE_FRAME_ROLE_RELOAD } from '~/composables/scopeFrameRole'
import { TEAM_ACCESS_GATE_RELOAD } from '~/composables/useTeamAccessGate'
import { useSupporterEntry, type SupporterEntryScopeType } from '~/composables/useSupporterEntry'
import { isFocusLost } from '~/utils/focusHandover'

const props = defineProps<{
  scopeType: SupporterEntryScopeType
  slug: string
  /** 親の childNotFound 経由（詳細の拒否が未確定）のときだけ true。先に詳細を 1 回取る。 */
  verifyDetail?: boolean
}>()

const emit = defineEmits<{ approved: [] }>()

/** 子ページ自身のゲート（useTeamAccessGate）配下なら、承認されたときにゲートを取り直す。 */
const reloadGate = inject(TEAM_ACCESS_GATE_RELOAD, null)
/** 個別ページの枠の中なら、承認されたときに枠の権限も取り直す（ハンバーガーが再読み込みなしで出る）。 */
const reloadFrameRole = inject(SCOPE_FRAME_ROLE_RELOAD, null)

const { view, name, followStatus, submitting, messageKey, errorKey, load, apply, cancel, refresh, generation } = useSupporterEntry({
  scopeType: () => props.scopeType,
  slug: () => props.slug,
  verifyDetail: props.verifyDetail,
})

let unmounted = false
onBeforeUnmount(() => { unmounted = true })

const entryCard = ref<InstanceType<typeof SupporterEntryCard> | null>(null)
const pendingCancelCard = ref<InstanceType<typeof SupporterPendingCancelCard> | null>(null)
const scopeNotFound = ref<InstanceType<typeof ScopeNotFound> | null>(null)
const errorBox = ref<HTMLElement | null>(null)

/** 今の表示を表す要素（見出し・状態の文言）へフォーカスを移す。 */
function focusCurrentView() {
  if (view.value === 'notFound') scopeNotFound.value?.focusHeading?.()
  else if (view.value === 'pendingCancel') pendingCancelCard.value?.focusStatus()
  else if (view.value === 'error') errorBox.value?.focus()
  else if (followStatus.value === 'PENDING') entryCard.value?.focusStatus()
  else entryCard.value?.focusHeading()
}

async function onApproved() {
  const started = generation()
  emit('approved')
  if (reloadGate) void reloadGate()
  // 取り直しの失敗は枠がエラーと再試行を出す（loadPermissions は例外を投げない）
  if (reloadFrameRole) void reloadFrameRole()
  if (!props.verifyDetail) return
  // 親の処理後もこの部品が残る（対象ルートがまだ拒否されている）なら、詳細を判定し直す
  await nextTick()
  if (unmounted || generation() !== started) return
  const reloading = load()
  const reloaded = generation()
  await reloading
  await nextTick()
  // 判定し直すと表示は作り直されるので、新しい表示へ移す
  if (!unmounted && generation() === reloaded && isFocusLost()) focusCurrentView()
}

/**
 * 申請・取消の完了後にフォーカスが失われていたら（送信中の disabled・ボタンの消滅）、今の状態を表す要素へ移す。
 * 利用者がほかの有効な要素に置いていれば動かさない。閉鎖・slug 切替で失効した操作でも動かさない。
 */
async function keepFocus<T>(operation: () => Promise<T>): Promise<T> {
  const started = generation()
  const stale = () => unmounted || generation() !== started
  const result = await operation()
  if (stale()) return result
  await nextTick()
  if (!stale() && isFocusLost()) focusCurrentView()
  return result
}

async function onApply() {
  if (await keepFocus(apply)) await onApproved()
}

async function onCancel() {
  await keepFocus(cancel)
}

async function onRefresh() {
  if (await refresh()) await onApproved()
}
</script>

<template>
  <div>
    <!-- 表示の切り替わりを読み上げる（この要素は差し替えず、中身だけが変わる） -->
    <div aria-live="polite">
      <div v-if="view === 'loading'" class="flex justify-center py-12">
        <LoadingBounce />
      </div>
      <SupporterEntryCard
        v-else-if="view === 'entry'"
        ref="entryCard"
        :name="name"
        :follow-status="followStatus"
        :submitting="submitting"
        :message-key="messageKey"
        @apply="onApply"
        @cancel="onCancel"
        @refresh="onRefresh"
      />
      <SupporterPendingCancelCard
        v-else-if="view === 'pendingCancel'"
        ref="pendingCancelCard"
        :submitting="submitting"
        :message-key="messageKey"
        @cancel="onCancel"
      />
      <div
        v-else-if="view === 'error'"
        ref="errorBox"
        tabindex="-1"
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
      <template v-else>
        <ScopeNotFound ref="scopeNotFound" />
        <!-- 申請が 409 で「見つかりません」に移ったときの理由（共有の ScopeNotFound には持たせない） -->
        <p
          v-if="messageKey"
          class="px-6 text-center text-sm text-red-600 dark:text-red-400"
          role="alert"
          data-testid="supporter-entry-message"
        >
          {{ $t(messageKey) }}
        </p>
      </template>
    </div>

    <!-- カードの下の戻り導線（「見つかりません」は自前で持つ） -->
    <div v-if="view === 'entry' || view === 'pendingCancel'" class="text-center">
      <NuxtLink to="/dashboard" class="inline-flex min-h-11 items-center text-primary-600 hover:underline">
        <i class="pi pi-arrow-left mr-1" aria-hidden="true" />
        {{ $t('common.scopeShell.back_to_dashboard') }}
      </NuxtLink>
    </div>
  </div>
</template>
