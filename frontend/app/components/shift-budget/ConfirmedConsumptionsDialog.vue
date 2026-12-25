<script setup lang="ts">
import { parseApiError } from '~/utils/apiError'
import { ALLOCATION_AMOUNT_KEYS } from '~/utils/shiftBudgetCorrection'
import type {
  AllocationResponse,
  ConfirmedConsumptionItem,
  ConfirmedConsumptionListResponse,
} from '~/types/shiftBudget'

/**
 * CMP-260910-1558: 割当の確定済み消化を一覧し、会計未計上のものを解除するダイアログ。
 *
 * <p>月次締めの部分適用（CMP-260910-1556）で「消化だけ確定して会計へ何も届いていない」割当は、
 * 確定済み消化が残るため削除できない。管理者（BUDGET_ADMIN）がここで中身を確かめ、
 * 会計未計上（月次仕訳 0 円・無し）に限って理由を添えて解除できる。会計計上済みの割当は
 * BE が 409 で拒否するため、解除の入力自体を出さずに理由を示す。</p>
 */
const props = defineProps<{
  organizationId: number | null
  allocation: AllocationResponse | null
}>()

const visible = defineModel<boolean>('visible', { required: true })

const emit = defineEmits<{
  released: []
  /** 開いた時点で取り直した割当詳細。 */
  refreshed: [allocation: AllocationResponse]
}>()

const { t } = useI18n()
const notification = useNotification()
const api = useShiftBudgetApi()
const { formatDateTime } = useDatetime()

const detail = ref<ConfirmedConsumptionListResponse | null>(null)
/** 明細と同じ時点の割当詳細。訂正累計・訂正後の額は、一覧表示時点の props ではなくこちらを出す。 */
const latest = ref<AllocationResponse | null>(null)
const loading = ref(false)
const loadError = ref('')
const reason = ref('')
const releasing = ref(false)
const releaseError = ref('')
let loadRequest = 0

const items = computed(() => detail.value?.items ?? [])
const trimmedReason = computed(() => reason.value.trim())
const canRelease = computed(() =>
  detail.value?.releasable === true && trimmedReason.value.length > 0 && !releasing.value,
)

function formatAmount(value: number | null | undefined): string {
  return (value ?? 0).toLocaleString()
}

async function load() {
  const request = ++loadRequest
  const organizationId = props.organizationId
  const allocation = props.allocation
  detail.value = null
  latest.value = null
  loadError.value = ''
  releaseError.value = ''
  reason.value = ''
  if (!organizationId || !allocation) return
  loading.value = true
  try {
    const [res, current] = await Promise.all([
      api.listConfirmedConsumptions(organizationId, allocation.id),
      api.getAllocation(organizationId, allocation.id),
    ])
    if (request !== loadRequest) return
    detail.value = res
    latest.value = current
    emit('refreshed', current)
  }
  catch (error) {
    if (request !== loadRequest) return
    loadError.value = parseApiError(error).message || t('shiftBudget.confirmedConsumption.loadError')
  }
  finally {
    if (request === loadRequest) loading.value = false
  }
}

async function release() {
  const organizationId = props.organizationId
  const allocation = props.allocation
  if (!canRelease.value || !organizationId || !allocation) return
  releasing.value = true
  releaseError.value = ''
  try {
    const res = await api.releaseConfirmedConsumptions(organizationId, allocation.id, trimmedReason.value)
    notification.success(t('shiftBudget.confirmedConsumption.releaseSuccess', { count: res.released_count }))
    visible.value = false
    emit('released')
  }
  catch (error) {
    const parsed = parseApiError(error)
    releaseError.value = parsed.fieldErrors.reason
      || parsed.message
      || t('shiftBudget.confirmedConsumption.releaseError')
    notification.error(releaseError.value)
  }
  finally {
    releasing.value = false
  }
}

watch(
  [
    () => visible.value,
    () => props.allocation?.id,
    () => ALLOCATION_AMOUNT_KEYS.map(key => props.allocation?.[key]).join(),
  ],
  ([isVisible, id], [wasVisible, previousId]) => {
    if (!isVisible) {
      ++loadRequest
      return
    }
    if (!wasVisible || id !== previousId) {
      load()
      return
    }
    // 開いたまま親の一覧の金額が変わった。取得中か表示と違えば取り直す（入力した解除理由は残す）。
    // 一覧の値が変わったときだけ動くので、一覧と詳細が食い違ったままでも繰り返さない
    const current = latest.value
    if (!loading.value && (!current || ALLOCATION_AMOUNT_KEYS.every(key => current[key] === props.allocation?.[key]))) return
    const typed = reason.value
    load()
    reason.value = typed
  },
  { immediate: true },
)
</script>

<template>
  <Dialog
    v-model:visible="visible"
    :header="t('shiftBudget.confirmedConsumption.title')"
    :style="{ width: '760px', maxWidth: '95vw' }"
    :closable="!releasing"
    :close-on-escape="!releasing"
    modal
  >
    <PageLoading v-if="loading" />

    <Message v-else-if="loadError" severity="error" :closable="false" data-testid="confirmed-consumptions-load-error">
      {{ loadError }}
    </Message>

    <div v-else-if="detail" class="flex flex-col gap-4" data-testid="confirmed-consumptions-body">
      <dl class="grid grid-cols-2 gap-3 text-sm sm:grid-cols-3">
        <div>
          <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.confirmedConsumption.count') }}</dt>
          <dd class="font-medium" data-testid="confirmed-consumptions-count">{{ detail.confirmed_count }}</dd>
        </div>
        <div>
          <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.confirmedConsumption.postedAmount') }}</dt>
          <dd class="font-medium">{{ formatAmount(detail.posted_amount) }} {{ allocation?.currency }}</dd>
        </div>
        <!-- 締めた時点の額（元明細の合計）・締め後の累計・訂正後の額は、それぞれ API の値をそのまま出す -->
        <div>
          <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.confirmedConsumption.closedAmount') }}</dt>
          <dd class="font-medium" data-testid="confirmed-consumptions-closed-amount">{{ formatAmount(detail.confirmed_amount) }} {{ allocation?.currency }}</dd>
        </div>
        <div>
          <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.confirmedConsumption.correctionTotal') }}</dt>
          <dd class="font-medium" data-testid="confirmed-consumptions-correction-total">{{ formatAmount(latest?.correction_delta_total) }} {{ allocation?.currency }}</dd>
        </div>
        <div>
          <dt class="text-surface-500 dark:text-surface-400">{{ t('shiftBudget.confirmedConsumption.correctedAmount') }}</dt>
          <dd class="font-medium" data-testid="confirmed-consumptions-corrected-amount">{{ formatAmount(latest?.confirmed_amount) }} {{ allocation?.currency }}</dd>
        </div>
      </dl>

      <DataTable :value="items" data-key="id" size="small" scrollable scroll-height="320px">
        <template #empty>
          <div class="py-4 text-center text-surface-500">{{ t('shiftBudget.confirmedConsumption.empty') }}</div>
        </template>
        <Column field="id" :header="t('shiftBudget.confirmedConsumption.id')" />
        <Column field="user_id" :header="t('shiftBudget.confirmedConsumption.user')" />
        <Column field="hours" :header="t('shiftBudget.confirmedConsumption.hours')" />
        <Column :header="t('shiftBudget.confirmedConsumption.amount')">
          <template #body="{ data }: { data: ConfirmedConsumptionItem }">
            {{ formatAmount(data.amount) }} {{ data.currency }}
          </template>
        </Column>
        <Column :header="t('shiftBudget.confirmedConsumption.confirmedAt')">
          <template #body="{ data }: { data: ConfirmedConsumptionItem }">
            <span data-testid="confirmed-consumption-confirmed-at">{{ formatDateTime(data.confirmed_at) }}</span>
          </template>
        </Column>
      </DataTable>

      <template v-if="detail.releasable">
        <Message severity="warn" :closable="false" data-testid="confirmed-consumptions-releasable">
          {{ t('shiftBudget.confirmedConsumption.releasableHint') }}
        </Message>
        <div>
          <label for="confirmed-consumptions-reason" class="mb-1 block text-sm font-medium">
            {{ t('shiftBudget.confirmedConsumption.reason') }}
          </label>
          <Textarea
            id="confirmed-consumptions-reason"
            v-model="reason"
            rows="3"
            class="w-full"
            :maxlength="500"
            :placeholder="t('shiftBudget.confirmedConsumption.reasonPlaceholder')"
            data-testid="confirmed-consumptions-reason"
          />
          <small class="text-surface-500">
            {{ t('shiftBudget.confirmedConsumption.releaseConfirm', {
              count: detail.confirmed_count,
              amount: formatAmount(detail.confirmed_amount),
            }) }}
          </small>
        </div>
      </template>
      <Message
        v-else-if="items.length > 0"
        severity="info"
        :closable="false"
        data-testid="confirmed-consumptions-posted"
      >
        {{ t('shiftBudget.confirmedConsumption.postedHint') }}
      </Message>

      <Message v-if="releaseError" severity="error" :closable="false" data-testid="confirmed-consumptions-release-error">
        {{ releaseError }}
      </Message>
    </div>

    <template #footer>
      <div class="flex justify-end gap-2">
        <Button
          :label="t('shiftBudget.confirmedConsumption.close')"
          severity="secondary"
          :disabled="releasing"
          @click="visible = false"
        />
        <Button
          v-if="detail?.releasable"
          :label="t('shiftBudget.confirmedConsumption.release')"
          severity="danger"
          :loading="releasing"
          :disabled="!canRelease"
          data-testid="confirmed-consumptions-release"
          @click="release"
        />
      </div>
    </template>
  </Dialog>
</template>
