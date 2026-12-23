<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import type { FailedEventResponse, FailedEventStatus } from '~/types/shiftBudget'
import { parseApiError } from '~/utils/apiError'

/**
 * F08.7 Phase 10-γ: 失敗イベント管理 (`/admin/shift-budget/failed-events`)。
 *
 * <p>Phase 10-β で追加した {@code shift_budget_failed_events} テーブルの管理 UI。
 * 状態別フィルタ + 個別 retry / resolve ボタン。</p>
 *
 * <p>権限:</p>
 * <ul>
 *   <li>BUDGET_VIEW: 一覧閲覧</li>
 *   <li>BUDGET_ADMIN: retry / resolve（バックエンドが権限不足時 403）</li>
 * </ul>
 */
definePageMeta({ middleware: 'auth' })

const { t } = useI18n()
const scopeStore = useScopeStore()
const notification = useNotification()
const { formatDateTime } = useDatetime()
const api = useShiftBudgetApi()

// ストアの組織 ID は数値 ID（文字列）。BE のヘッダ X-Organization-Id は数値のみ受けるため number で扱う（CMP-261126-1100）
const organizationId = computed(() => {
  if (scopeStore.current.type !== 'organization') return null
  const id = Number(scopeStore.current.id)
  return Number.isSafeInteger(id) && id > 0 ? id : null
})

// 入口ガード（CMP-261121-2127）。BE の閲覧系 API と同じく「組織に在籍し BUDGET_VIEW を持つ」利用者だけを通す
// （組織の ADMIN / DEPUTY_ADMIN というロールでは判定しない）。判定が通るまで API を呼ばず本文も出さない。
// 組織スコープ以外は対象外で、ページ自身の「組織を選択」案内に任せる。
const budgetAccess = useShiftBudgetAdminAccess()
/**
 * 予算の管理操作（BUDGET_ADMIN）を出してよいかの判定。
 * BE は権限が無ければ 403 を返す（その防御は外していない）。ここでは弾かれる操作を
 * そもそも画面に出さないために使う。CMP-260913-1251。
 */
const { canManageBudget } = budgetAccess
const { ready } = useShiftBudgetViewGuard(budgetAccess)


const events = ref<FailedEventResponse[]>([])
const loading = ref(false)
const page = ref(0)
const pageSize = ref(20)

const statusFilter = ref<FailedEventStatus | null>(null)

const statusOptions = computed<{ label: string; value: FailedEventStatus | null }[]>(() => [
  { label: t('shiftBudget.failedEvent.filterAll'), value: null },
  { label: t('shiftBudget.failedEvent.statusValue.PENDING'), value: 'PENDING' },
  { label: t('shiftBudget.failedEvent.statusValue.RETRYING'), value: 'RETRYING' },
  { label: t('shiftBudget.failedEvent.statusValue.SUCCEEDED'), value: 'SUCCEEDED' },
  { label: t('shiftBudget.failedEvent.statusValue.EXHAUSTED'), value: 'EXHAUSTED' },
  { label: t('shiftBudget.failedEvent.statusValue.MANUAL_RESOLVED'), value: 'MANUAL_RESOLVED' },
])

const retryConfirmVisible = ref(false)
const retryTarget = ref<FailedEventResponse | null>(null)
const resolveConfirmVisible = ref(false)
const resolveTarget = ref<FailedEventResponse | null>(null)
/** 再実行・手動補正済の送信中。確定の二重送信と、送信中のダイアログの開閉を止める。 */
const submitting = ref(false)

async function load() {
  // 入口ガードの判定が通るまで API を呼ばない。
  if (!ready.value) return
  if (!organizationId.value) {
    events.value = []
    return
  }
  loading.value = true
  try {
    events.value = await api.listFailedEvents(
      organizationId.value,
      statusFilter.value,
      page.value,
      pageSize.value,
    )
  }
  catch {
    notification.error(t('shiftBudget.failedEvent.loadError'))
  }
  finally {
    loading.value = false
  }
}

function statusSeverity(status: string): 'info' | 'warn' | 'danger' | 'success' | 'secondary' {
  switch (status) {
    case 'PENDING':
      return 'info'
    case 'RETRYING':
      return 'warn'
    case 'EXHAUSTED':
      return 'danger'
    case 'SUCCEEDED':
    case 'MANUAL_RESOLVED':
      return 'success'
    default:
      return 'secondary'
  }
}

function statusLabel(status: string): string {
  const key = `shiftBudget.failedEvent.statusValue.${status}`
  // 未知ステータスは raw 値を返す
  return t(key, status)
}

/**
 * 種別コード（BE の enum 名）を利用者向けの名称に変換する。未知の種別は生コードを出さず汎用名にする。
 * CMP-260909-0544: 生コードや生の error_message は内部情報の混入経路になるため画面へ出さない。
 */
const KNOWN_EVENT_TYPES = [
  'CONSUMPTION_RECORD', 'CONSUMPTION_CANCEL', 'THRESHOLD_ALERT', 'WORKFLOW_START', 'NOTIFICATION_SEND', 'MONTHLY_CLOSE',
]
function knownEventType(type: string): string {
  return KNOWN_EVENT_TYPES.includes(type) ? type : 'UNKNOWN'
}
function eventTypeLabel(type: string): string {
  return t(`shiftBudget.failedEvent.eventTypeValue.${knownEventType(type)}`)
}
/** 種別に応じた分かりやすい説明。BE の error_message（例外クラス名・SQL を含み得る）は使わない。 */
function eventSummary(type: string): string {
  return t(`shiftBudget.failedEvent.summaryValue.${knownEventType(type)}`)
}

function openRetry(event: FailedEventResponse) {
  if (submitting.value || !canRetry(event)) return
  retryTarget.value = event
  retryConfirmVisible.value = true
}

/**
 * 再試行 API は実行に失敗しても 200 を返すので、応答の status で結果を分ける（CMP-260909-2152）。
 * MANUAL_RESOLVED は実行中に手動補正されて結果が捨てられた場合、RETRYING は後続の着手が実行中の場合に返る。
 */
function notifyRetryResult(status: FailedEventStatus) {
  switch (status) {
    case 'SUCCEEDED':
      notification.success(t('shiftBudget.failedEvent.retrySuccess'))
      break
    case 'PENDING':
      notification.error(t('shiftBudget.failedEvent.retryFailed'))
      break
    case 'EXHAUSTED':
      notification.error(t('shiftBudget.failedEvent.retryExhausted'))
      break
    case 'MANUAL_RESOLVED':
      notification.info(t('shiftBudget.failedEvent.retryManualResolved'))
      break
    default:
      notification.info(t('shiftBudget.failedEvent.retryProcessing'))
  }
}

/** 409 のときは、読み直した一覧のその行の状態に合わせて案内する。 */
function notifyRetryConflict(id: number) {
  if (events.value.find(event => event.id === id)?.status === 'SUCCEEDED') {
    notification.info(t('shiftBudget.failedEvent.retryAlreadySucceeded'))
    return
  }
  notification.warn(t('shiftBudget.failedEvent.retryConflict'))
}

function closeRetry() {
  retryConfirmVisible.value = false
  retryTarget.value = null
}

async function confirmRetry() {
  const target = retryTarget.value
  if (submitting.value || !target || !organizationId.value || !canRetry(target)) return
  submitting.value = true
  try {
    const result = await api.retryFailedEvent(organizationId.value, target.id)
    closeRetry()
    notifyRetryResult(result.status)
    await load()
  }
  catch (error) {
    const conflict = parseApiError(error)
    if (conflict.status !== 409 || conflict.code !== 'SHIFT_BUDGET_031') {
      notification.error(t('shiftBudget.failedEvent.retryError'))
      return
    }
    closeRetry()
    await load()
    notifyRetryConflict(target.id)
  }
  finally {
    submitting.value = false
  }
}

/** 実際に再実行できる種別だけを提供する。EXHAUSTEDの運用再試行は許可する。 */
function canRetry(event: FailedEventResponse): boolean {
  return ['THRESHOLD_ALERT', 'WORKFLOW_START', 'NOTIFICATION_SEND'].includes(event.event_type)
    && event.status !== 'SUCCEEDED' && event.status !== 'MANUAL_RESOLVED'
}

/** 解決済み（再実行成功・手動補正済）の行には補正済マークを出さない。 */
function canResolve(event: FailedEventResponse): boolean {
  return event.status !== 'SUCCEEDED' && event.status !== 'MANUAL_RESOLVED'
}

function openResolve(event: FailedEventResponse) {
  if (submitting.value || !canResolve(event)) return
  resolveTarget.value = event
  resolveConfirmVisible.value = true
}

async function confirmResolve() {
  const target = resolveTarget.value
  if (submitting.value || !target || !organizationId.value) return
  submitting.value = true
  try {
    await api.resolveFailedEvent(organizationId.value, target.id)
    notification.success(t('shiftBudget.failedEvent.resolveSuccess'))
    resolveConfirmVisible.value = false
    resolveTarget.value = null
    await load()
  }
  catch {
    notification.error(t('shiftBudget.failedEvent.resolveError'))
  }
  finally {
    submitting.value = false
  }
}

watch(organizationId, () => {
  load()
})
watch(statusFilter, () => {
  page.value = 0
  load()
})
whenAdminGuardReady(ready, load)
</script>

<template>
  <div v-if="ready" class="mx-auto max-w-7xl">
    <div class="mb-4 flex items-center justify-between">
      <PageHeader :title="t('shiftBudget.failedEvent.title')" />
      <Select
        v-model="statusFilter"
        :options="statusOptions"
        option-label="label"
        option-value="value"
        :placeholder="t('shiftBudget.failedEvent.filterStatus')"
        class="w-56"
      />
    </div>
    <p class="mb-4 text-sm text-surface-500">{{ t('shiftBudget.failedEvent.subtitle') }}</p>

    <Message v-if="!organizationId" severity="warn" :closable="false" class="mb-4">
      {{ t('shiftBudget.scope.selectOrganization') }}
    </Message>

    <PageLoading v-else-if="loading" />

    <DataTable
      v-else
      :value="events"
      striped-rows
      scrollable
      data-key="id"
      table-style="min-width: 95rem"
    >
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ t('shiftBudget.failedEvent.empty') }}</div>
      </template>
      <Column field="id" :header="t('shiftBudget.failedEvent.id')" style="width: 80px" />
      <Column :header="t('shiftBudget.failedEvent.eventType')" style="width: 200px">
        <template #body="{ data }: { data: FailedEventResponse }">
          <span>{{ eventTypeLabel(data.event_type) }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.failedEvent.sourceId')" style="width: 100px">
        <template #body="{ data }: { data: FailedEventResponse }">
          <span>{{ data.source_id ?? '-' }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.failedEvent.summary')" style="min-width: 20rem">
        <template #body="{ data }: { data: FailedEventResponse }">
          <span class="text-sm">{{ eventSummary(data.event_type) }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.failedEvent.retryCount')" style="width: 100px">
        <template #body="{ data }: { data: FailedEventResponse }">
          <span class="font-medium">{{ data.retry_count }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.failedEvent.lastRetriedAt')" style="width: 180px">
        <template #body="{ data }: { data: FailedEventResponse }">
          <span class="text-sm">{{ formatDateTime(data.last_retried_at) }}</span>
        </template>
      </Column>
      <Column :header="t('shiftBudget.failedEvent.status')" style="width: 160px">
        <template #body="{ data }: { data: FailedEventResponse }">
          <Tag :value="statusLabel(data.status)" :severity="statusSeverity(data.status)" />
        </template>
      </Column>
      <Column :header="t('shiftBudget.failedEvent.createdAt')" style="width: 180px">
        <template #body="{ data }: { data: FailedEventResponse }">
          <span class="text-sm">{{ formatDateTime(data.created_at) }}</span>
        </template>
      </Column>
      <!-- 表を横に送っても対象の行を追えるよう操作列を右に固定する。狭い画面はボタンを縦に積んで列幅を抑える。 -->
      <Column
        v-if="canManageBudget"
        :header="t('shiftBudget.failedEvent.actions')"
        frozen
        align-frozen="right"
        style="width: 1%; white-space: nowrap"
      >
        <template #body="{ data }: { data: FailedEventResponse }">
          <div class="flex flex-col gap-1 sm:flex-row">
            <Button
              v-if="canRetry(data)"
              :label="t('shiftBudget.failedEvent.retry')"
              class="whitespace-nowrap"
              size="small"
              severity="secondary"
              @click="openRetry(data)"
            />
            <Button
              v-if="canResolve(data)"
              :label="t('shiftBudget.failedEvent.resolve')"
              class="whitespace-nowrap"
              size="small"
              severity="warn"
              outlined
              @click="openResolve(data)"
            />
          </div>
        </template>
      </Column>
    </DataTable>

    <Dialog
      v-model:visible="retryConfirmVisible"
      :header="t('shiftBudget.failedEvent.retry')"
      :style="{ width: '450px' }"
      :closable="!submitting"
      :close-on-escape="!submitting"
      modal
    >
      <div v-if="retryTarget">
        <p class="py-2">
          {{ t('shiftBudget.failedEvent.retryConfirm', { id: retryTarget.id }) }}
        </p>
        <dl class="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 pb-2 text-sm">
          <dt class="text-surface-500">{{ t('shiftBudget.failedEvent.eventType') }}</dt>
          <dd>{{ eventTypeLabel(retryTarget.event_type) }}</dd>
          <dt class="text-surface-500">{{ t('shiftBudget.failedEvent.sourceId') }}</dt>
          <dd>{{ retryTarget.source_id ?? '-' }}</dd>
        </dl>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            :disabled="submitting"
            @click="retryConfirmVisible = false"
          />
          <Button
            :label="t('shiftBudget.failedEvent.retry')"
            :loading="submitting"
            :disabled="submitting"
            @click="confirmRetry"
          />
        </div>
      </template>
    </Dialog>

    <Dialog
      v-model:visible="resolveConfirmVisible"
      :header="t('shiftBudget.failedEvent.resolve')"
      :style="{ width: '450px' }"
      :closable="!submitting"
      :close-on-escape="!submitting"
      modal
    >
      <div v-if="resolveTarget">
        <p class="py-2">
          {{ t('shiftBudget.failedEvent.resolveConfirm', { id: resolveTarget.id }) }}
        </p>
        <dl class="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 pb-2 text-sm">
          <dt class="text-surface-500">{{ t('shiftBudget.failedEvent.eventType') }}</dt>
          <dd>{{ eventTypeLabel(resolveTarget.event_type) }}</dd>
          <dt class="text-surface-500">{{ t('shiftBudget.failedEvent.sourceId') }}</dt>
          <dd>{{ resolveTarget.source_id ?? '-' }}</dd>
        </dl>
        <p class="py-2 text-sm">{{ t('shiftBudget.failedEvent.resolveDescription') }}</p>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            :disabled="submitting"
            @click="resolveConfirmVisible = false"
          />
          <Button
            :label="t('shiftBudget.failedEvent.resolve')"
            severity="warn"
            :loading="submitting"
            :disabled="submitting"
            @click="confirmResolve"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
