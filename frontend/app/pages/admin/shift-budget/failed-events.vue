<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import type { FailedEventResponse, FailedEventStatus } from '~/types/shiftBudget'
import { parseApiError } from '~/utils/apiError'
import { runWithRequestTimeout, STARTUP_REQUEST_TIMEOUT_MS } from '~/utils/requestTimeout'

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
/** 直近の一覧取得の失敗。空の一覧（該当なし）と区別して、画面内に再読み込みを出す。 */
const loadFailure = ref<{ error: unknown } | null>(null)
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
/**
 * 操作列のボタン文言の幅。main.css は 767px 以下で `.p-button-label` の折り返しを許すので、内容の幅を明示しないと
 * 固定列が 1 文字幅まで縮む。狭い画面では上限を超える長い言語だけ 2 行にして、固定列が表を覆わないようにする。
 */
const actionButtonPt = { label: { class: 'w-max max-w-[6.5rem] md:max-w-none' } }

/** 再実行・手動補正済の送信中。確定の二重送信と、送信中のダイアログの開閉を止める。 */
const submitting = ref(false)
/** 確認ダイアログを開いたときの組織。確定時に今の組織と一致することを確かめる。 */
let dialogOrganizationId: number | null = null

/**
 * 再実行・手動補正の待ち時間の上限。BE の行ロック待ち（MySQL 既定 50 秒）や中継（Cloudflare 100 秒）より
 * 長くし、サーバーがまだ応答し得る要求を画面側で先に打ち切らない。
 */
const OPERATION_TIMEOUT_MS = 120_000

/** 画面の世代。組織の切り替えと離脱で進め、古い操作の応答は案内も再取得もせずに捨てる。 */
let screenGeneration = 0
/** 一覧取得の世代。新しい取得（絞り込みの変更を含む）が始まったら、古い応答は捨てる。 */
let loadGeneration = 0

/**
 * 一覧を取得する。戻り値は「今の画面の最新の一覧を取得できたか」。
 *
 * @param notifyFailure 失敗を loadError で案内するか。操作後の読み直しは呼び出し元が 1 件だけ案内するので false
 */
async function load(notifyFailure = true): Promise<boolean> {
  // 入口ガードの判定が通るまで API を呼ばない。
  if (!ready.value) return false
  const generation = ++loadGeneration
  const orgId = organizationId.value
  if (!orgId) {
    events.value = []
    loadFailure.value = null
    loading.value = false
    return false
  }
  loading.value = true
  const outcome = await runWithRequestTimeout(
    signal => api.listFailedEvents(orgId, statusFilter.value, page.value, pageSize.value, signal),
    STARTUP_REQUEST_TIMEOUT_MS,
  )
  if (generation !== loadGeneration) return false
  loading.value = false
  if (outcome.status !== 'success') {
    // 古い行を残すと、完了済みの行まで操作できてしまうので捨てる。
    events.value = []
    loadFailure.value = { error: outcome.status === 'error' ? outcome.error : undefined }
    if (notifyFailure) notification.error(t('shiftBudget.failedEvent.loadError'))
    return false
  }
  events.value = outcome.value
  loadFailure.value = null
  return true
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
  dialogOrganizationId = organizationId.value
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

function closeRetry() {
  retryConfirmVisible.value = false
  retryTarget.value = null
}

function closeResolve() {
  resolveConfirmVisible.value = false
  resolveTarget.value = null
}

/** BE が拒否と返した（4xx）。通信断・時間切れ・5xx は、実行されたかどうかが分からない。 */
function isRejected(status: number | undefined): boolean {
  return status !== undefined && status >= 400 && status < 500
}

/**
 * 操作後に一覧を読み直し、その行の状態を返して案内する。読み直せなければ、その旨だけを案内する。
 * 絞り込みで対象の行が一覧から外れたときは、状態を読めないので絞り込みを戻すよう案内する。
 * 読み直しの間に組織の切り替え・離脱があれば何も案内しない。
 */
async function reloadAndNotify(targetId: number, notify: () => void) {
  const generation = screenGeneration
  const reloaded = await load(false)
  if (generation !== screenGeneration) return
  if (!reloaded) notification.warn(t('shiftBudget.failedEvent.latestStateUnknown'))
  else if (statusFilter.value !== null && statusOf(targetId) === undefined) {
    notification.warn(t('shiftBudget.failedEvent.rowFilteredOut'))
  }
  else notify()
}

function statusOf(id: number): FailedEventStatus | undefined {
  return events.value.find(event => event.id === id)?.status
}

/** 確定してよいか。開いた後に組織が変わった・管理権限が失われた場合は送らない。 */
function canSubmit(): boolean {
  return !submitting.value && canManageBudget.value && organizationId.value === dialogOrganizationId
}

async function confirmRetry() {
  const target = retryTarget.value
  const orgId = organizationId.value
  if (!target || !orgId || !canSubmit() || !canRetry(target)) return
  const generation = screenGeneration
  submitting.value = true
  try {
    const outcome = await runWithRequestTimeout(
      signal => api.retryFailedEvent(orgId, target.id, signal),
      OPERATION_TIMEOUT_MS,
    )
    if (generation !== screenGeneration) return
    if (outcome.status === 'success') {
      closeRetry()
      notifyRetryResult(outcome.value.status)
      await load()
      return
    }
    const failure = outcome.status === 'error' ? parseApiError(outcome.error) : null
    if (failure?.status === 409 && failure.code === 'SHIFT_BUDGET_031') {
      closeRetry()
      await reloadAndNotify(target.id, () => {
        if (statusOf(target.id) === 'SUCCEEDED') {
          notification.info(t('shiftBudget.failedEvent.retryAlreadySucceeded'))
        }
        else {
          notification.warn(t('shiftBudget.failedEvent.retryConflict'))
        }
      })
    }
    else if (isRejected(failure?.status)) {
      notification.error(t('shiftBudget.failedEvent.retryError'))
    }
    else {
      closeRetry()
      await reloadAndNotify(target.id, () => {
        if (statusOf(target.id) === 'SUCCEEDED') {
          notification.success(t('shiftBudget.failedEvent.retryAlreadySucceeded'))
        }
        else {
          notification.warn(t('shiftBudget.failedEvent.resultUnknown'))
        }
      })
    }
  }
  finally {
    // 世代が進んでいたら submitting は切り替え側が戻している。新しい画面の送信中を解かない。
    if (generation === screenGeneration) submitting.value = false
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
  dialogOrganizationId = organizationId.value
  resolveTarget.value = event
  resolveConfirmVisible.value = true
}

async function confirmResolve() {
  const target = resolveTarget.value
  const orgId = organizationId.value
  if (!target || !orgId || !canSubmit()) return
  const generation = screenGeneration
  submitting.value = true
  try {
    const outcome = await runWithRequestTimeout(
      signal => api.resolveFailedEvent(orgId, target.id, signal),
      OPERATION_TIMEOUT_MS,
    )
    if (generation !== screenGeneration) return
    if (outcome.status === 'success') {
      notification.success(t('shiftBudget.failedEvent.resolveSuccess'))
      closeResolve()
      await load()
    }
    else if (outcome.status === 'error' && isRejected(parseApiError(outcome.error).status)) {
      notification.error(t('shiftBudget.failedEvent.resolveError'))
    }
    else {
      closeResolve()
      await reloadAndNotify(target.id, () => {
        if (statusOf(target.id) === 'MANUAL_RESOLVED') {
          notification.success(t('shiftBudget.failedEvent.resolveSuccess'))
        }
        else {
          notification.warn(t('shiftBudget.failedEvent.resultUnknown'))
        }
      })
    }
  }
  finally {
    if (generation === screenGeneration) submitting.value = false
  }
}

/** 組織の切り替え時に、前の組織の一覧・対象・ダイアログと、進行中の要求を捨てる。 */
function resetForOrganization() {
  screenGeneration++
  loadGeneration++
  events.value = []
  loadFailure.value = null
  loading.value = false
  submitting.value = false
  dialogOrganizationId = null
  closeRetry()
  closeResolve()
}

onBeforeUnmount(() => {
  screenGeneration++
  loadGeneration++
})

watch(organizationId, () => {
  resetForOrganization()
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

    <DashboardErrorState
      v-else-if="loadFailure"
      :error="loadFailure.error"
      :title="t('shiftBudget.failedEvent.loadError')"
      :show-retry="true"
      :retry-label="t('shiftBudget.failedEvent.reload')"
      testid="failed-events-load-error"
      @retry="load()"
    />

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
          <div class="flex flex-col gap-1 lg:flex-row">
            <Button
              v-if="canRetry(data)"
              :label="t('shiftBudget.failedEvent.retry')"
              class="whitespace-nowrap"
              :pt="actionButtonPt"
              size="small"
              severity="secondary"
              @click="openRetry(data)"
            />
            <Button
              v-if="canResolve(data)"
              :label="t('shiftBudget.failedEvent.resolve')"
              class="whitespace-nowrap"
              :pt="actionButtonPt"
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
