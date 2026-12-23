<script setup lang="ts">
import { useShiftBudgetAdminAccess } from '~/composables/shift/useShiftBudgetAdminAccess'
import { useShiftBudgetViewGuard } from '~/composables/shift/useShiftBudgetViewGuard'
import { parseApiError } from '~/utils/apiError'
import {
  CORRECTION_REASON_MAX,
  CorrectionHistoryUnstableError,
  buildCorrectionLines,
  classifyCorrectionError,
  correctionLineKey,
  createCorrectionCommandTracker,
  fetchAllCorrections,
  latestCorrectionByLine,
  selectClosePeriod,
  validateCorrectionInput,
} from '~/utils/shiftBudgetCorrection'
import type {
  CorrectionClose,
  CorrectionInputError,
  CorrectionLine,
  CorrectionRow,
  OriginalLineSource,
} from '~/utils/shiftBudgetCorrection'
import type { AllocationClosePeriodResponse } from '~/types/shiftBudget'

/**
 * CMP-260909-2152 締めと訂正の履歴（`/admin/shift-budget/close-corrections?allocationId={id}&month={YYYY-MM}`。F08.7 §6.8）。
 *
 * <p>閲覧は組織の BUDGET_VIEW、明細の節と訂正・取消・取消の取消は BUDGET_ADMIN のみ。金額は API の値をそのまま出す。</p>
 */
definePageMeta({ middleware: 'auth' })

const { t, locale } = useI18n()
const route = useRoute()
const scopeStore = useScopeStore()
const notification = useNotification()
const api = useShiftBudgetApi()
const { formatDateTime } = useDatetime()

const organizationId = computed(() => {
  if (scopeStore.current.type !== 'organization') return null
  const id = Number(scopeStore.current.id)
  return Number.isSafeInteger(id) && id > 0 ? id : null
})

const budgetAccess = useShiftBudgetAdminAccess()
const { canManageBudget } = budgetAccess
const { ready } = useShiftBudgetViewGuard(budgetAccess)

const allocationId = computed(() => {
  const raw = route.query.allocationId
  if (typeof raw !== 'string' || !/^[1-9]\d*$/.test(raw)) return null
  const id = Number(raw)
  return Number.isSafeInteger(id) ? id : null
})
/** 指定なしは undefined。配列などの想定外の形は空文字（＝無効な指定）。 */
const queryMonth = computed(() => {
  const raw = route.query.month
  if (raw === undefined) return undefined
  return typeof raw === 'string' ? raw : ''
})

interface PeriodData {
  close: CorrectionClose
  items: CorrectionRow[]
  originals: OriginalLineSource[]
}

type Status = 'loading' | 'invalid' | 'notClosed' | 'error' | 'unstable' | 'blocked' | 'ready'

const status = ref<Status>('loading')
const loadError = shallowRef<unknown>(null)
const currency = ref('')
const periods = ref<AllocationClosePeriodResponse[]>([])
const periodKey = ref('')
const data = shallowRef<PeriodData | null>(null)
/** BUDGET_025 / 033: この締め期間の操作をすべて止める理由。 */
const blockedMessage = ref('')
const refreshing = ref(false)
/** 登録後などの再取得に失敗している（表示が古いので操作させない）。 */
const reloadFailed = ref(false)
const conflict = ref(false)
/** 取得の世代。後から始めた取得の応答だけを反映する。 */
let generation = 0

// ===== ダイアログ =====

type DialogMode = 'MODIFY' | 'CANCEL' | 'REVERSE'
interface DialogTarget {
  mode: DialogMode
  lineKey: string
  correctionId: string | null
}

const dialog = ref<DialogTarget | null>(null)
const formHours = ref('')
const formRate = ref('')
const formReason = ref('')
const submitting = ref(false)
const dialogError = ref('')
/** 開いているダイアログの送信結果が分からない（閉じたら取り直す）。 */
let resultUnknown = false
/** ダイアログの開閉の世代。古い送信の応答が今のダイアログを変えないようにする。 */
let operation = 0

interface PendingCommand {
  tracker: ReturnType<typeof createCorrectionCommandTracker>
  sends: number
}
/** 対象ごとの送信待ち・結果不明の要求。組織・割当・期間が変わったら捨てる。 */
const commands = new Map<string, PendingCommand>()

function closeDialogState() {
  ++operation
  dialog.value = null
  submitting.value = false
  dialogError.value = ''
  resultUnknown = false
}

function resetPeriodState() {
  ++generation
  closeDialogState()
  commands.clear()
  data.value = null
  blockedMessage.value = ''
  refreshing.value = false
  reloadFailed.value = false
  conflict.value = false
  loadError.value = null
}

async function fetchPeriodData(organization: number, allocation: number, key: string): Promise<PeriodData> {
  const [history, confirmed] = await Promise.all([
    fetchAllCorrections((page, size) => api.listMonthlyCloseCorrections(organization, allocation, key, page, size)),
    canManageBudget.value ? api.listConfirmedConsumptions(organization, allocation) : null,
  ])
  const originals = (confirmed?.items ?? []).map(item => ({
    ...(item as Required<typeof item>),
    work_date: item.work_date ?? '',
    close_period_key: item.close_period_key ?? null,
  }))
  return { ...history, originals }
}

function applyLoadError(error: unknown) {
  if (error instanceof CorrectionHistoryUnstableError) {
    status.value = 'unstable'
    return
  }
  const info = classifyCorrectionError(error)
  if (info.action === 'notClosed') {
    status.value = 'notClosed'
  }
  else if (info.action === 'block') {
    blockedMessage.value = info.message ?? t('shiftBudget.corrections.submitError')
    status.value = 'blocked'
  }
  else {
    loadError.value = error
    status.value = 'error'
  }
}

async function loadPeriod() {
  const organization = organizationId.value
  const allocation = allocationId.value
  if (!organization || !allocation) return
  const request = ++generation
  status.value = 'loading'
  try {
    const next = await fetchPeriodData(organization, allocation, periodKey.value)
    if (request !== generation) return
    data.value = next
    status.value = 'ready'
  }
  catch (error) {
    if (request !== generation) return
    applyLoadError(error)
  }
}

async function load() {
  // 入口ガードの判定が通るまで API を呼ばない。
  if (!ready.value) return
  resetPeriodState()
  periods.value = []
  periodKey.value = ''
  currency.value = ''
  const organization = organizationId.value
  if (!organization) return
  const allocation = allocationId.value
  if (!allocation) {
    status.value = 'invalid'
    return
  }
  const request = generation
  status.value = 'loading'
  try {
    const [detail, list] = await Promise.all([
      api.getAllocation(organization, allocation),
      api.listAllocationClosePeriods(organization, allocation),
    ])
    if (request !== generation) return
    currency.value = detail.currency
    periods.value = list.items
    const selection = selectClosePeriod(
      list.items.map(p => ({ period_key: p.period_key, closed: p.closed === true })),
      queryMonth.value,
    )
    if (selection.kind !== 'selected') {
      status.value = selection.kind
      return
    }
    periodKey.value = selection.periodKey
    await loadPeriod()
  }
  catch (error) {
    if (request !== generation) return
    applyLoadError(error)
  }
}

/** 同じ締め期間を取り直す。失敗しても表示は残し、操作を止めて再読込を促す。 */
async function refresh() {
  const organization = organizationId.value
  const allocation = allocationId.value
  if (!organization || !allocation || !data.value) return
  const request = ++generation
  refreshing.value = true
  try {
    const next = await fetchPeriodData(organization, allocation, periodKey.value)
    if (request !== generation) return
    data.value = next
    for (const command of commands.values()) command.tracker.discardStale(next.close.revision)
    reloadFailed.value = false
  }
  catch (error) {
    if (request !== generation) return
    const info = classifyCorrectionError(error)
    if (info.action === 'block') blockedMessage.value = info.message ?? t('shiftBudget.corrections.submitError')
    else reloadFailed.value = true
  }
  finally {
    if (request === generation) refreshing.value = false
  }
}

const periodOptions = computed(() => periods.value.map(p => ({
  value: p.period_key,
  label: `${p.period_key} (${t('shiftBudget.closePeriod.label', { start: p.period_start, end: p.period_end })})`,
})))

async function selectPeriod(key: string) {
  resetPeriodState()
  periodKey.value = key
  void navigateTo({ query: { ...route.query, month: key } }, { replace: true })
  if (periods.value.some(p => p.period_key === key && p.closed === true)) await loadPeriod()
  else status.value = 'notClosed'
}

watch(organizationId, () => {
  // 取り直しは入口ガードの再判定が通ってから（whenAdminGuardReady）。旧組織の表示と応答はここで捨てる
  resetPeriodState()
  status.value = 'loading'
})
watch(allocationId, () => { void load() })
watch(queryMonth, (month) => {
  if (month !== periodKey.value) void load()
})
whenAdminGuardReady(ready, load)

// ===== 表示 =====

const showData = computed(() => status.value === 'ready' && data.value !== null)
const operable = computed(() => canManageBudget.value && !blockedMessage.value)
const operationsDisabled = computed(() => refreshing.value || reloadFailed.value)

const lines = computed(() => (data.value && canManageBudget.value
  ? buildCorrectionLines(data.value.originals, data.value.items, periodKey.value)
  : []))

const reversibleIds = computed(() => {
  if (!data.value || !operable.value) return new Set<string>()
  const unknown = new Set(lines.value.filter(l => l.periodUnknown).map(l => l.key))
  return new Set([...latestCorrectionByLine(data.value.items).values()]
    .filter(row => !unknown.has(correctionLineKey(row)))
    .map(row => row.id))
})

const amount = (value: number) => `${value.toLocaleString(locale.value)} ${currency.value}`

const loadErrorMessage = computed(() => parseApiError(loadError.value).message)

// ===== 登録 =====

const dialogLine = computed(() => lines.value.find(l => l.key === dialog.value?.lineKey) ?? null)

const validation = computed<{ errors: CorrectionInputError[]; value: { hours: number; hourlyRate: number; reason: string } | null }>(() => {
  if (dialog.value?.mode === 'MODIFY') {
    const line = dialogLine.value
    if (!line) return { errors: [], value: null }
    const result = validateCorrectionInput(
      { hours: formHours.value, hourlyRate: formRate.value, reason: formReason.value },
      line,
    )
    return result.ok ? { errors: [], value: result.value } : { errors: result.errors, value: null }
  }
  const reason = formReason.value.trim()
  if (!reason) return { errors: ['REASON_REQUIRED'], value: null }
  if (reason.length > CORRECTION_REASON_MAX) return { errors: ['REASON_TOO_LONG'], value: null }
  return { errors: [], value: { hours: 0, hourlyRate: 0, reason } }
})

const canSubmit = computed(() => validation.value.value !== null && !submitting.value && !operationsDisabled.value
  && operable.value)

function openDialog(target: DialogTarget, line: CorrectionLine | null) {
  closeDialogState()
  conflict.value = false
  formHours.value = line ? String(line.hours) : ''
  formRate.value = line ? String(line.hourlyRate) : ''
  formReason.value = ''
  dialog.value = target
}

const openModify = (line: CorrectionLine) =>
  openDialog({ mode: 'MODIFY', lineKey: line.key, correctionId: null }, line)
const openCancel = (line: CorrectionLine) =>
  openDialog({ mode: 'CANCEL', lineKey: line.key, correctionId: null }, line)
const openReverse = (row: CorrectionRow) =>
  openDialog({ mode: 'REVERSE', lineKey: correctionLineKey(row), correctionId: row.id }, null)

function userCloseDialog() {
  const unknown = resultUnknown
  closeDialogState()
  if (unknown) void refresh()
}

/** 取り直した結果、開いているダイアログの対象がまだ操作できるか。 */
function dialogTargetRemains(target: DialogTarget): boolean {
  if (target.mode === 'REVERSE') return target.correctionId !== null && reversibleIds.value.has(target.correctionId)
  const line = lines.value.find(l => l.key === target.lineKey)
  return !!line && !line.periodUnknown && (target.mode === 'MODIFY' || line.status === 'CONFIRMED')
}

async function submit() {
  const target = dialog.value
  const value = validation.value.value
  const organization = organizationId.value
  const allocation = allocationId.value
  const key = periodKey.value
  if (!target || !value || !organization || !allocation || !data.value || !canSubmit.value) return
  const line = dialogLine.value
  if (target.mode !== 'REVERSE' && !line) return

  const sentOperation = operation
  const sameContext = () => organization === organizationId.value && allocation === allocationId.value
    && key === periodKey.value
  const commandKey = `${target.mode}:${target.correctionId ?? target.lineKey}`
  const command = commands.get(commandKey)
    ?? { tracker: createCorrectionCommandTracker(() => crypto.randomUUID()), sends: 0 }
  commands.set(commandKey, command)
  const send = ++command.sends
  const revision = data.value.close.revision

  const lineIds = line?.lineKind === 'ADDED'
    ? { line_kind: 'ADDED' as const, added_line_id: line.addedLineId }
    : { line_kind: 'ORIGINAL' as const, consumption_id: line?.consumptionId }

  submitting.value = true
  dialogError.value = ''
  try {
    if (target.mode === 'REVERSE') {
      await api.reverseMonthlyCloseCorrection(organization, allocation, key, target.correctionId!,
        command.tracker.prepare({ reason: value.reason }, revision))
    }
    else {
      const intent = target.mode === 'MODIFY'
        ? { kind: 'MODIFY' as const, ...lineIds, hours: value.hours, hourly_rate: value.hourlyRate, reason: value.reason }
        : { kind: 'CANCEL' as const, ...lineIds, reason: value.reason }
      await api.createMonthlyCloseCorrection(organization, allocation, key, command.tracker.prepare(intent, revision))
    }
    if (send === command.sends) command.tracker.settle('success')
    if (!sameContext()) return
    notification.success(t('shiftBudget.corrections.success'))
    conflict.value = false
    if (sentOperation === operation) closeDialogState()
    await refresh()
  }
  catch (error) {
    const info = classifyCorrectionError(error)
    if (send === command.sends) command.tracker.settle(info.action === 'unknown' ? 'unknown' : 'rejected')
    if (!sameContext()) return
    // 送信元のダイアログを閉じた・開き直した後の応答は、今のダイアログに触れない
    const current = sentOperation === operation
    if (info.action === 'unknown') {
      if (!current) {
        await refresh()
        return
      }
      resultUnknown = true
      dialogError.value = t('shiftBudget.corrections.unknownResult')
    }
    else if (info.action === 'refetch') {
      if (current) conflict.value = true
      await refresh()
      // 取り直しに成功して対象が無くなっていたら閉じる（失敗中は送信を止めて再読込を促す）
      if (sentOperation === operation && !reloadFailed.value && !dialogTargetRemains(target)) closeDialogState()
    }
    else if (info.action === 'block') {
      blockedMessage.value = info.message ?? t('shiftBudget.corrections.submitError')
      if (current) closeDialogState()
    }
    else if (info.action === 'notClosed') {
      resetPeriodState()
      status.value = 'notClosed'
    }
    else if (current) {
      dialogError.value = info.message ?? t('shiftBudget.corrections.submitError')
    }
  }
  finally {
    if (sentOperation === operation) submitting.value = false
  }
}

const dialogTitle = computed(() => {
  if (dialog.value?.mode === 'CANCEL') return t('shiftBudget.corrections.cancelLine')
  if (dialog.value?.mode === 'REVERSE') return t('shiftBudget.corrections.reverse')
  return t('shiftBudget.corrections.modify')
})
</script>

<template>
  <div v-if="ready" class="mx-auto flex max-w-5xl flex-col gap-4">
    <PageHeader :title="t('shiftBudget.corrections.title')" back-to="/admin/shift-budget/allocations" />

    <Message v-if="!organizationId" severity="warn" :closable="false">
      {{ t('shiftBudget.scope.selectOrganization') }}
    </Message>

    <template v-else>
      <label v-if="periodOptions.length > 0" class="flex min-w-0 flex-col gap-1 text-sm">
        <span>{{ t('shiftBudget.corrections.periodLabel') }}</span>
        <Select
          :model-value="periodKey"
          data-testid="close-corrections-period"
          :options="periodOptions"
          option-label="label"
          option-value="value"
          :disabled="operationsDisabled"
          class="w-full md:w-96"
          @update:model-value="selectPeriod"
        />
      </label>

      <Message v-if="blockedMessage" severity="error" :closable="false" data-testid="close-corrections-blocked">
        {{ blockedMessage }}
      </Message>
      <Message v-if="conflict && !dialog" severity="warn" :closable="false" data-testid="close-corrections-conflict">
        {{ t('shiftBudget.corrections.conflictRetry') }}
      </Message>
      <Message v-if="reloadFailed" severity="error" :closable="false" data-testid="close-corrections-reload-failed">
        <div class="flex flex-wrap items-center gap-3">
          <span>{{ t('shiftBudget.corrections.reloadFailed') }}</span>
          <Button
            data-testid="close-corrections-reload"
            :label="t('shiftBudget.corrections.reload')"
            :loading="refreshing"
            size="small"
            class="min-h-11"
            @click="refresh"
          />
        </div>
      </Message>

      <Message v-if="status === 'invalid'" severity="warn" :closable="false" data-testid="close-corrections-invalid">
        {{ t('shiftBudget.corrections.invalidTarget') }}
      </Message>
      <PageLoading v-else-if="status === 'loading'" />
      <Message v-else-if="status === 'notClosed'" severity="info" :closable="false" data-testid="close-corrections-not-closed">
        {{ t('shiftBudget.corrections.notClosed') }}
      </Message>
      <DashboardErrorState
        v-else-if="status === 'error'"
        :error="loadError"
        :message="loadErrorMessage"
        testid="close-corrections-load-error"
        @retry="load"
      />
      <Message v-else-if="status === 'unstable'" severity="warn" :closable="false" data-testid="close-corrections-unstable">
        <div class="flex flex-wrap items-center gap-3">
          <span>{{ t('shiftBudget.corrections.unstable') }}</span>
          <Button :label="t('shiftBudget.corrections.reload')" size="small" class="min-h-11" @click="load" />
        </div>
      </Message>

      <template v-else-if="showData && data">
        <Message v-if="!canManageBudget" severity="info" :closable="false" data-testid="close-corrections-view-only">
          {{ t('shiftBudget.corrections.viewOnly') }}
        </Message>

        <div class="grid gap-4 md:grid-cols-3">
          <SectionCard :title="t('shiftBudget.corrections.originalSection')">
            <dl class="flex flex-col gap-2 text-sm">
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.originalAmount') }}</dt>
                <dd class="text-lg font-semibold" data-testid="close-summary-original-amount">{{ amount(data.close.original_amount) }}</dd>
              </div>
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.lineCount') }}</dt>
                <dd data-testid="close-summary-line-count">{{ data.close.original_line_count }}</dd>
              </div>
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.closedAt') }}</dt>
                <dd data-testid="close-summary-closed-at">{{ formatDateTime(data.close.closed_at) }}</dd>
              </div>
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.closeActor') }}</dt>
                <dd>
                  {{ t(`shiftBudget.corrections.closeActorKind.${data.close.close_actor_kind}`) }}
                  <span v-if="data.close.close_actor_user_id !== null">
                    {{ t('shiftBudget.uncounted.userLabel', { id: data.close.close_actor_user_id }) }}
                  </span>
                </dd>
              </div>
            </dl>
          </SectionCard>
          <SectionCard :title="t('shiftBudget.corrections.afterSection')">
            <dl class="flex flex-col gap-2 text-sm">
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.correctionDeltaTotal') }}</dt>
                <dd class="text-lg font-semibold" data-testid="close-summary-correction-total">{{ amount(data.close.correction_delta_total) }}</dd>
              </div>
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.addedCount') }}</dt>
                <dd data-testid="close-summary-added-count">{{ data.close.added_count }}</dd>
              </div>
              <div>
                <dt class="text-surface-500">{{ t('shiftBudget.corrections.addedAmount') }}</dt>
                <dd data-testid="close-summary-added-amount">{{ amount(data.close.added_amount) }}</dd>
                <dd class="text-xs text-surface-500">{{ t('shiftBudget.corrections.addedIsBreakdown') }}</dd>
              </div>
            </dl>
          </SectionCard>
          <SectionCard :title="t('shiftBudget.corrections.totalSection')">
            <dl class="text-sm">
              <dt class="text-surface-500">{{ t('shiftBudget.corrections.postedTotal') }}</dt>
              <dd class="text-lg font-semibold" data-testid="close-summary-posted-total">{{ amount(data.close.posted_total) }}</dd>
            </dl>
          </SectionCard>
        </div>

        <CorrectionLineList
          v-if="canManageBudget"
          :lines="lines"
          :currency="currency"
          :operable="operable"
          :disabled="operationsDisabled"
          @modify="openModify"
          @cancel="openCancel"
        />
        <CorrectionHistoryList
          :rows="data.items"
          :currency="currency"
          :show-values="canManageBudget"
          :reversible-ids="reversibleIds"
          :disabled="operationsDisabled"
          @reverse="openReverse"
        />
      </template>
    </template>

    <Dialog
      :visible="dialog !== null"
      :header="dialogTitle"
      :style="{ width: '440px', maxWidth: '95vw' }"
      modal
      @update:visible="(value: boolean) => { if (!value) userCloseDialog() }"
    >
      <div v-if="dialog" class="flex flex-col gap-3">
        <Message v-if="conflict" severity="warn" :closable="false" data-testid="close-corrections-conflict">
          {{ t('shiftBudget.corrections.conflictRetry') }}
        </Message>
        <p v-if="dialogLine" class="text-sm text-surface-600">
          {{ t('shiftBudget.uncounted.userLabel', { id: dialogLine.userId }) }} / {{ dialogLine.workDate }}
        </p>
        <template v-if="dialog.mode === 'MODIFY'">
          <label class="flex flex-col gap-1 text-sm">
            <span>{{ t('shiftBudget.corrections.hours') }}</span>
            <InputText v-model="formHours" data-testid="correction-hours" type="number" min="0.01" max="999.99" step="0.01" />
          </label>
          <label class="flex flex-col gap-1 text-sm">
            <span>{{ t('shiftBudget.corrections.rate') }}</span>
            <InputText v-model="formRate" data-testid="correction-rate" type="number" min="0" step="0.01" />
          </label>
        </template>
        <label class="flex flex-col gap-1 text-sm">
          <span>{{ t('shiftBudget.corrections.reason') }}</span>
          <Textarea v-model="formReason" data-testid="correction-reason" rows="3" :maxlength="CORRECTION_REASON_MAX" />
        </label>
        <p class="text-xs text-surface-500" data-testid="correction-visibility-note">{{ t('shiftBudget.corrections.visibilityNote') }}</p>
        <ul v-if="validation.errors.length > 0" class="text-xs text-orange-600">
          <li v-for="code in validation.errors" :key="code">{{ t(`shiftBudget.corrections.errors.${code}`) }}</li>
        </ul>
        <Message v-if="dialogError" severity="error" :closable="false" data-testid="correction-dialog-error">
          {{ dialogError }}
        </Message>
      </div>
      <template #footer>
        <div class="flex justify-end gap-2">
          <Button
            data-testid="correction-dialog-cancel"
            :label="t('shiftBudget.allocation.form.cancel')"
            severity="secondary"
            @click="userCloseDialog"
          />
          <Button
            data-testid="correction-submit"
            :label="t('shiftBudget.corrections.submit')"
            :loading="submitting"
            :disabled="!canSubmit"
            @click="submit"
          />
        </div>
      </template>
    </Dialog>
  </div>
</template>
