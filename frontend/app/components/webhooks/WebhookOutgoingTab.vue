<script setup lang="ts">
import { z } from 'zod'
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'
import { webhookErrorMessage } from '~/utils/webhookErrorMessage'
import type {
  WebhookDelivery,
  WebhookDeliveryFailureReason,
  WebhookDeliveryFormat,
  WebhookDeliveryStatus,
  WebhookEndpointResponse,
} from '~/types/webhook'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

const props = defineProps<{
  scopeType: 'ORGANIZATION' | 'TEAM'
  scopeId: string
}>()

const { t } = useI18n()
const webhookApi = useWebhookApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { success, warn, error: showError } = useNotification()
const { confirmAction } = useConfirmDialog()
const { formatDateTime } = useDatetime()

const scopePrefix = computed(() => props.scopeType === 'TEAM' ? 'team' : 'organization')

const OUTGOING_EVENT_TYPES = computed(() => [
  { key: `${scopePrefix.value}.member.joined`, label: t('webhook.outgoing.event_member_joined') },
  { key: `${scopePrefix.value}.member.left`, label: t('webhook.outgoing.event_member_left') },
  { key: `${scopePrefix.value}.event.created`, label: t('webhook.outgoing.event_event_created') },
  { key: `${scopePrefix.value}.schedule.updated`, label: t('webhook.outgoing.event_schedule_updated') },
])

/** 配信ログの種別。画面が知らない種別は、生の値のまま出す。 */
function eventTypeLabel(eventType: string) {
  return OUTGOING_EVENT_TYPES.value.find((evt) => evt.key === eventType)?.label ?? eventType
}

const DELIVERY_FORMATS = computed<{ value: WebhookDeliveryFormat; label: string }[]>(() => [
  { value: 'GENERIC', label: t('webhook.outgoing.format_generic') },
  { value: 'SLACK', label: t('webhook.outgoing.format_slack') },
])
function deliveryFormatLabel(value: WebhookDeliveryFormat) {
  return DELIVERY_FORMATS.value.find((format) => format.value === value)?.label
}

const DELIVERY_STATUS = computed<Record<WebhookDeliveryStatus, { label: string; severity: string }>>(() => ({
  PENDING: { label: t('webhook.outgoing.pending'), severity: 'secondary' },
  SENDING: { label: t('webhook.outgoing.sending'), severity: 'info' },
  SUCCESS: { label: t('webhook.outgoing.succeeded'), severity: 'success' },
  FAILED: { label: t('webhook.outgoing.failed'), severity: 'danger' },
  RETRYING: { label: t('webhook.outgoing.retry_waiting'), severity: 'warn' },
}))

/** 配信の状態。BE が状態を増やしても描画を落とさないよう、画面が知らない状態は生の値のまま出す。 */
function deliveryStatus(status: string) {
  const known: Partial<Record<string, { label: string; severity: string }>> = DELIVERY_STATUS.value
  return known[status] ?? { label: status, severity: 'secondary' }
}

const FAILURE_REASON = computed<Record<WebhookDeliveryFailureReason, string>>(() => ({
  HTTP_STATUS: t('webhook.outgoing.failure_reason.http_status'),
  TIMEOUT: t('webhook.outgoing.failure_reason.timeout'),
  INVALID_URL: t('webhook.outgoing.failure_reason.invalid_url'),
  UNRESOLVED_HOST: t('webhook.outgoing.failure_reason.unresolved_host'),
  BLOCKED_ADDRESS: t('webhook.outgoing.failure_reason.blocked_address'),
  TLS: t('webhook.outgoing.failure_reason.tls'),
  CONNECTION: t('webhook.outgoing.failure_reason.connection'),
  EXPIRED: t('webhook.outgoing.failure_reason.expired'),
  ENDPOINT_STOPPED: t('webhook.outgoing.failure_reason.endpoint_stopped'),
  NO_LONGER_DELIVERABLE: t('webhook.outgoing.failure_reason.no_longer_deliverable'),
}))

/** 直近の失敗の理由。理由が無い・画面が知らない理由なら undefined。 */
function failureReasonLabel({ failureReason }: Pick<WebhookDelivery, 'failureReason'>) {
  const known: Partial<Record<string, string>> = FAILURE_REASON.value
  return failureReason ? known[failureReason] : undefined
}

const UNSENT_REASONS: (WebhookDeliveryFailureReason | null)[] = ['EXPIRED', 'ENDPOINT_STOPPED', 'NO_LONGER_DELIVERABLE']

/** 実際に済んだ自動リトライの回数。retryCount は予約した数なので、待っている・送信中・取りやめた1回を引く。 */
function completedRetries({ status, failureReason, retryCount }: WebhookDelivery) {
  const lastIsUnfinished = status === 'RETRYING' || status === 'SENDING'
    || (status === 'FAILED' && UNSENT_REASONS.includes(failureReason))
  return lastIsUnfinished ? Math.max(retryCount - 1, 0) : retryCount
}

/** 次に送る時刻。送信を待っている状態のときだけ意味を持つ。 */
function nextAttemptAt(delivery: WebhookDelivery) {
  return delivery.status === 'PENDING' || delivery.status === 'RETRYING' ? delivery.nextAttemptAt : null
}

// ===== 送信Webhook =====
const endpoints = ref<WebhookEndpointResponse[]>([])
const endpointsLoading = ref(false)
/** 一時停止・再開の処理中の宛先。 */
const switchingEndpointIds = ref(new Set<number>())
/** テスト送信の結果を待っている宛先。 */
const testingEndpointIds = ref(new Set<number>())

const showEndpointDialog = ref(false)
const editingEndpoint = ref<WebhookEndpointResponse | null>(null)
const endpointSaving = ref(false)
const selectedEventTypes = ref<string[]>([])
const selectedFormat = ref<WebhookDeliveryFormat>('GENERIC')

// 作成の応答でだけ返る署名用の鍵
const showSecretDialog = ref(false)
const issuedSecret = ref('')

const endpointSchema = z.object({
  name: z
    .string({ error: () => t('webhook.common.name_required') })
    .trim()
    .min(1, { error: () => t('webhook.common.name_required') })
    .max(100, { error: () => t('webhook.common.max_100') }),
  url: z
    .string({ error: () => t('webhook.outgoing.url_invalid') })
    .url({ error: () => t('webhook.outgoing.url_invalid') })
    .max(1000, { error: () => t('webhook.outgoing.url_max') }),
  description: z.string().max(500, { error: () => t('webhook.common.max_500') }).optional(),
  timeoutMs: z
    .number({ error: (issue) => issue.input === undefined ? undefined : t('webhook.outgoing.timeout_required') })
    .int()
    .min(1000, { error: () => t('webhook.outgoing.timeout_min') })
    .max(30000, { error: () => t('webhook.outgoing.timeout_max') })
    .optional(),
})
type EndpointForm = z.infer<typeof endpointSchema>

const {
  defineField: defineEndpointField,
  handleSubmit: handleEndpointSubmit,
  resetForm: resetEndpointForm,
  errors: endpointErrors,
} = useForm<EndpointForm>({
  validationSchema: toTypedSchema(endpointSchema),
})

const [epName, epNameAttrs] = defineEndpointField('name')
const [epUrl, epUrlAttrs] = defineEndpointField('url')
const [epDescription, epDescriptionAttrs] = defineEndpointField('description')
const [epTimeoutMs, epTimeoutMsAttrs] = defineEndpointField('timeoutMs')

// 配信ログパネル
const showDeliveryPanel = ref(false)
const selectedEndpoint = ref<WebhookEndpointResponse | null>(null)
const deliveries = ref<WebhookDelivery[]>([])
const deliveriesLoading = ref(false)
const deliveriesLoadFailed = ref(false)
let latestDeliveriesRequest = 0
const retryingDeliveryId = ref<number | null>(null)

/** 失敗の連続で自動停止した宛先か（手動の無効と見分ける）。 */
function isAutoDisabled(ep: WebhookEndpointResponse) {
  return !ep.isActive && ep.autoDisabledAt !== null
}

async function loadEndpoints() {
  endpointsLoading.value = true
  try {
    const res = await webhookApi.getEndpoints(props.scopeType, await resolveScopeNumericId(props.scopeType, props.scopeId))
    endpoints.value = res.data
    // 配信ログを開いている宛先も最新にする。削除されていたら配信ログを閉じる
    if (selectedEndpoint.value) {
      const latest = res.data.find((ep) => ep.id === selectedEndpoint.value?.id)
      if (latest) selectedEndpoint.value = latest
      else showDeliveryPanel.value = false
    }
  } catch {
    showError(t('webhook.outgoing.load_failed'))
  } finally {
    endpointsLoading.value = false
  }
}

function openCreateEndpoint() {
  editingEndpoint.value = null
  selectedEventTypes.value = []
  selectedFormat.value = 'GENERIC'
  // 編集で入れた値が初期値として残るので、空で置き換える
  resetEndpointForm({ values: {} }, { force: true })
  showEndpointDialog.value = true
}

function openEditEndpoint(ep: WebhookEndpointResponse) {
  editingEndpoint.value = ep
  selectedEventTypes.value = [...ep.eventTypes]
  selectedFormat.value = ep.deliveryFormat
  resetEndpointForm({
    values: {
      name: ep.name,
      url: ep.url,
      description: ep.description ?? '',
      timeoutMs: ep.timeoutMs ?? undefined,
    },
  })
  showEndpointDialog.value = true
}

function toggleEventType(key: string) {
  const idx = selectedEventTypes.value.indexOf(key)
  if (idx >= 0) {
    selectedEventTypes.value.splice(idx, 1)
  } else {
    selectedEventTypes.value.push(key)
  }
}

const onSaveEndpoint = handleEndpointSubmit(async (values) => {
  // 連打や変換中の Enter で submit が続けて届いても、保存は1回だけ
  if (endpointSaving.value) return
  endpointSaving.value = true
  try {
    if (editingEndpoint.value) {
      await webhookApi.updateEndpoint(editingEndpoint.value.id, {
        name: values.name,
        url: values.url,
        description: values.description,
        timeoutMs: values.timeoutMs,
        eventTypes: selectedEventTypes.value,
        deliveryFormat: selectedFormat.value,
      })
      success(t('webhook.outgoing.updated'))
    } else {
      const { data } = await webhookApi.createEndpoint({
        scopeType: props.scopeType,
        scopeId: await resolveScopeNumericId(props.scopeType, props.scopeId),
        name: values.name,
        url: values.url,
        description: values.description,
        timeoutMs: values.timeoutMs,
        eventTypes: selectedEventTypes.value,
        deliveryFormat: selectedFormat.value,
      })
      success(t('webhook.outgoing.created'))
      issuedSecret.value = data.signingSecret
      showSecretDialog.value = true
    }
    showEndpointDialog.value = false
    await loadEndpoints()
  } catch (error) {
    const generic = editingEndpoint.value ? t('webhook.outgoing.update_failed') : t('webhook.common.create_failed')
    showError(webhookErrorMessage(error, generic))
  } finally {
    endpointSaving.value = false
  }
})

// 閉じ方を問わず、閉じたら鍵の値を画面に残さない
watch(showSecretDialog, (visible) => {
  if (!visible) issuedSecret.value = ''
})

async function copySecret() {
  try {
    await navigator.clipboard.writeText(issuedSecret.value)
    success(t('webhook.outgoing.secret_copied'))
  } catch {
    showError(t('webhook.common.copy_failed'))
  }
}

async function deleteEndpoint(ep: WebhookEndpointResponse) {
  if (!confirm(t('webhook.outgoing.delete_confirm', { name: ep.name }))) return
  try {
    await webhookApi.deleteEndpoint(ep.id)
    success(t('webhook.outgoing.deleted'))
    await loadEndpoints()
  } catch {
    showError(t('webhook.common.delete_failed'))
  }
}

async function setEndpointActive(ep: WebhookEndpointResponse, isActive: boolean) {
  if (switchingEndpointIds.value.has(ep.id)) return
  switchingEndpointIds.value.add(ep.id)
  try {
    await webhookApi.updateEndpoint(ep.id, { isActive })
    success(isActive ? t('webhook.outgoing.resumed') : t('webhook.outgoing.paused'))
    await loadEndpoints()
  } catch {
    showError(isActive ? t('webhook.outgoing.resume_failed') : t('webhook.outgoing.pause_failed'))
  } finally {
    switchingEndpointIds.value.delete(ep.id)
  }
}

function confirmPause(ep: WebhookEndpointResponse) {
  confirmAction({
    header: t('webhook.outgoing.pause_title'),
    message: t('webhook.outgoing.pause_confirm', { name: ep.name }),
    acceptLabel: t('webhook.outgoing.pause'),
    rejectLabel: t('button.cancel'),
    onAccept: () => setEndpointActive(ep, false),
  })
}

async function testEndpoint(ep: WebhookEndpointResponse) {
  testingEndpointIds.value.add(ep.id)
  try {
    const { data } = await webhookApi.testEndpoint(ep.id)
    if (data.success) {
      success(t('webhook.outgoing.test_succeeded', { name: ep.name }))
      return
    }
    const reason = failureReasonLabel(data)
    const status = data.statusCode === null ? undefined : `HTTP ${data.statusCode}`
    showError(
      t('webhook.outgoing.test_failed', { name: ep.name }),
      [status, reason].filter(Boolean).join(': ') || t('webhook.outgoing.no_response'),
    )
  } catch (error) {
    if (getApiErrorCode(error) === 'WEBHOOK_012') warn(t('webhook.outgoing.test_rate_limited'))
    // 業務コードの無い 429（基盤のレート制限）は、useApi が待つよう案内している
    else if (getLoadErrorHttpStatus(error) !== 429) showError(t('webhook.outgoing.test_error'))
  } finally {
    testingEndpointIds.value.delete(ep.id)
  }
}

async function loadDeliveries(endpointId: number) {
  if (selectedEndpoint.value?.id !== endpointId) return
  // 待っている間に取り直したり別の宛先を開いたりしたら、古い応答は捨てる
  const request = ++latestDeliveriesRequest
  deliveriesLoading.value = true
  try {
    const res = await webhookApi.getDeliveries(endpointId)
    if (request !== latestDeliveriesRequest) return
    deliveries.value = res.data
    deliveriesLoadFailed.value = false
  } catch {
    if (request !== latestDeliveriesRequest) return
    deliveriesLoadFailed.value = true
    showError(t('webhook.outgoing.deliveries_load_failed'))
  } finally {
    if (request === latestDeliveriesRequest) deliveriesLoading.value = false
  }
}

async function openDeliveryPanel(ep: WebhookEndpointResponse) {
  selectedEndpoint.value = ep
  // 取得に失敗しても、前に開いた宛先の配信ログを残さない
  deliveries.value = []
  showDeliveryPanel.value = true
  await loadDeliveries(ep.id)
}

async function retryDelivery(delivery: WebhookDelivery) {
  retryingDeliveryId.value = delivery.id
  try {
    await webhookApi.retryDelivery(delivery.id)
    success(t('webhook.outgoing.retried'))
    await loadDeliveries(delivery.endpointId)
  } catch (error) {
    await handleRetryError(error, delivery.endpointId)
  } finally {
    retryingDeliveryId.value = null
  }
}

/** 画面の表示が古くて断られたとき（409）は、理由を伝えて最新の状態に直す。 */
async function handleRetryError(error: unknown, endpointId: number) {
  const code = getApiErrorCode(error)
  if (code === 'WEBHOOK_017') {
    showError(t('webhook.outgoing.retry_not_failed'))
    await loadDeliveries(endpointId)
  } else if (code === 'WEBHOOK_018') {
    showError(t('webhook.outgoing.retry_endpoint_inactive'))
    await loadEndpoints()
    if (showDeliveryPanel.value) await loadDeliveries(endpointId)
  } else {
    showError(t('webhook.outgoing.retry_failed'))
  }
}

onMounted(async () => {
  await loadEndpoints()
})
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between gap-3">
      <p class="text-sm text-surface-500">{{ $t('webhook.outgoing.intro') }}</p>
      <Button :label="$t('webhook.common.add')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openCreateEndpoint" />
    </div>

    <PageLoading v-if="endpointsLoading" />

    <div v-else-if="endpoints.length === 0" class="py-8 text-center text-surface-500">{{ $t('webhook.outgoing.empty') }}</div>
    <DataTable v-else :value="endpoints" data-key="id" striped-rows table-class="whitespace-nowrap">
      <Column :header="$t('webhook.outgoing.name_url')">
        <template #body="{ data }">
          <div class="min-w-56 whitespace-normal">
            <div class="break-words font-medium">{{ data.name }}</div>
            <div class="break-all text-xs text-surface-400">{{ data.url }}</div>
            <Tag :value="deliveryFormatLabel(data.deliveryFormat)" severity="secondary" class="mt-1 text-xs" />
            <div v-if="isAutoDisabled(data)" class="mt-1 text-xs text-red-500">
              {{ $t('webhook.outgoing.auto_disabled_at', { date: formatDateTime(data.autoDisabledAt) }) }}
            </div>
          </div>
        </template>
      </Column>
      <Column :header="$t('webhook.outgoing.event_count')" style="width: 100px">
        <template #body="{ data }">
          <Tag :value="$t('webhook.outgoing.event_count_value', { count: data.eventTypes.length })" severity="info" />
        </template>
      </Column>
      <Column :header="$t('webhook.common.status')" style="width: 90px">
        <template #body="{ data }">
          <div class="flex flex-col items-start gap-1 whitespace-nowrap">
            <Tag v-if="isAutoDisabled(data)" :value="$t('webhook.outgoing.auto_disabled')" severity="danger" />
            <Tag
              v-else
              :value="data.isActive ? $t('webhook.common.active') : $t('webhook.common.inactive')"
              :severity="data.isActive ? 'success' : 'secondary'"
            />
            <Button
              v-if="data.isActive"
              :label="$t('webhook.outgoing.pause')"
              size="small"
              class="w-max"
              severity="secondary"
              outlined
              :loading="switchingEndpointIds.has(data.id)"
              @click="confirmPause(data)"
            />
            <Button
              v-else
              :label="$t('webhook.outgoing.resume')"
              size="small"
              class="w-max"
              severity="success"
              outlined
              :loading="switchingEndpointIds.has(data.id)"
              @click="setEndpointActive(data, true)"
            />
          </div>
        </template>
      </Column>
      <Column :header="$t('webhook.outgoing.last_delivery')" style="width: 160px">
        <template #body="{ data }">
          <span class="text-sm">
            {{ data.lastDeliveredAt
              ? formatDateTime(data.lastDeliveredAt)
              : '—' }}
          </span>
        </template>
      </Column>
      <Column :header="$t('webhook.outgoing.failure_count')" style="width: 70px">
        <template #body="{ data }">
          <Tag
            v-if="data.failureCount > 0"
            :value="`${data.failureCount}`"
            severity="danger"
          />
          <span v-else class="text-sm text-surface-400">0</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 200px">
        <template #body="{ data }">
          <div class="flex w-max gap-1 whitespace-nowrap">
            <Button :label="$t('button.edit')" size="small" severity="info" text @click="openEditEndpoint(data)" />
            <Button
              :label="$t('webhook.outgoing.test')"
              size="small"
              severity="secondary"
              text
              :loading="testingEndpointIds.has(data.id)"
              @click="testEndpoint(data)"
            />
            <Button :label="$t('webhook.outgoing.delivery_log')" size="small" severity="secondary" text @click="openDeliveryPanel(data)" />
            <Button :label="$t('button.delete')" size="small" severity="danger" text @click="deleteEndpoint(data)" />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- 配信ログサイドパネル -->
    <Drawer
      v-model:visible="showDeliveryPanel"
      position="right"
      :style="{ width: 'min(480px, 100vw)' }"
      :header="$t('webhook.outgoing.delivery_log_title', { name: selectedEndpoint?.name ?? '' })"
    >
      <div class="mb-3 flex justify-end">
        <Button
          v-if="selectedEndpoint"
          :label="$t('webhook.outgoing.refresh_deliveries')"
          icon="pi pi-refresh"
          class="min-h-11"
          severity="secondary"
          outlined
          :loading="deliveriesLoading"
          @click="loadDeliveries(selectedEndpoint.id)"
        />
      </div>
      <PageLoading v-if="deliveriesLoading && deliveries.length === 0" />
      <div v-else-if="deliveries.length === 0" class="py-8 text-center text-surface-500">
        {{ $t(deliveriesLoadFailed ? 'webhook.outgoing.deliveries_load_failed' : 'webhook.outgoing.deliveries_empty') }}
      </div>
      <div v-else class="flex flex-col gap-3">
        <Message v-if="selectedEndpoint && !selectedEndpoint.isActive" class="m-px" severity="warn" :closable="false">
          {{ $t('webhook.outgoing.retry_disabled') }}
        </Message>
        <div
          v-for="d in deliveries"
          :key="d.id"
          data-testid="webhook-delivery"
          class="rounded-lg border border-surface-200 p-3 dark:border-surface-700"
        >
          <div class="mb-2 flex items-center justify-between">
            <span class="font-medium text-sm">{{ eventTypeLabel(d.eventType) }}</span>
            <Tag
              :value="deliveryStatus(d.status).label"
              :severity="deliveryStatus(d.status).severity"
            />
          </div>
          <div class="mb-1 flex items-center gap-2 text-xs text-surface-500">
            <!-- 送信待ち・送信中はまだ応答が無いのが普通なので、応答なしとは書かない -->
            <template v-if="d.statusCode !== null || (d.status === 'FAILED' && !failureReasonLabel(d))">
              <span>{{ d.statusCode !== null ? `HTTP ${d.statusCode}` : $t('webhook.outgoing.no_response') }}</span>
              <span>•</span>
            </template>
            <span>{{ formatDateTime(d.sentAt) }}</span>
          </div>
          <p v-if="failureReasonLabel(d)" class="mb-1 text-sm">{{ failureReasonLabel(d) }}</p>
          <div class="flex flex-wrap gap-x-3 text-xs text-surface-500">
            <span>{{ $t('webhook.outgoing.retry_count', { count: completedRetries(d) }) }}</span>
            <span v-if="nextAttemptAt(d)">
              {{ $t('webhook.outgoing.next_attempt', { date: formatDateTime(nextAttemptAt(d)) }) }}
            </span>
          </div>
          <div v-if="d.status === 'FAILED'" class="mt-2">
            <Button
              :label="$t('webhook.outgoing.retry')"
              size="small"
              severity="warning"
              icon="pi pi-refresh"
              :loading="retryingDeliveryId === d.id"
              :disabled="!selectedEndpoint?.isActive"
              @click="retryDelivery(d)"
            />
          </div>
        </div>
      </div>
    </Drawer>

    <!-- 送信Webhookダイアログ -->
    <Dialog
      v-model:visible="showEndpointDialog"
      :header="editingEndpoint ? $t('webhook.outgoing.edit_title') : $t('webhook.outgoing.create_title')"
      :style="{ width: '560px' }"
      :breakpoints="{ '640px': '92vw' }"
      modal
    >
      <form class="flex flex-col gap-4" @submit.prevent="onSaveEndpoint">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.common.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="epName" v-bind="epNameAttrs" class="w-full" :placeholder="$t('webhook.outgoing.name_placeholder')" />
          <p v-if="endpointErrors.name" class="mt-1 text-xs text-red-500">{{ endpointErrors.name }}</p>
        </div>
        <div>
          <p id="endpoint-format-label" class="mb-2 text-sm font-medium">{{ $t('webhook.outgoing.format') }}</p>
          <div
            role="radiogroup"
            aria-labelledby="endpoint-format-label"
            class="flex flex-wrap gap-4 rounded-lg border border-surface-300 p-3 dark:border-surface-700"
          >
            <div v-for="format in DELIVERY_FORMATS" :key="format.value" class="flex items-center gap-2">
              <RadioButton
                v-model="selectedFormat"
                :input-id="`endpoint-format-${format.value}`"
                name="endpoint-delivery-format"
                :value="format.value"
              />
              <label :for="`endpoint-format-${format.value}`" class="cursor-pointer text-sm">{{ format.label }}</label>
            </div>
          </div>
          <p v-if="selectedFormat === 'SLACK'" class="mt-1 text-xs text-surface-500">
            {{ $t('webhook.outgoing.format_slack_hint') }}
          </p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">URL <span class="text-red-500">*</span></label>
          <InputText
            v-model="epUrl"
            v-bind="epUrlAttrs"
            class="w-full"
            placeholder="https://example.com/webhook"
          />
          <p v-if="endpointErrors.url" class="mt-1 text-xs text-red-500">{{ endpointErrors.url }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.common.description') }}</label>
          <Textarea v-model="epDescription" v-bind="epDescriptionAttrs" class="w-full" rows="2" />
          <p v-if="endpointErrors.description" class="mt-1 text-xs text-red-500">{{ endpointErrors.description }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.outgoing.timeout_ms') }}</label>
          <InputNumber
            v-model="epTimeoutMs"
            v-bind="epTimeoutMsAttrs"
            class="w-full"
            placeholder="10000"
            :min="1000"
            :max="30000"
          />
          <p v-if="endpointErrors.timeoutMs" class="mt-1 text-xs text-red-500">{{ endpointErrors.timeoutMs }}</p>
        </div>
        <div>
          <label class="mb-2 block text-sm font-medium">{{ $t('webhook.outgoing.event_types') }}</label>
          <div class="rounded-lg border border-surface-300 p-3 dark:border-surface-700">
            <div
              v-for="evt in OUTGOING_EVENT_TYPES"
              :key="evt.key"
              class="flex items-center gap-2 py-1"
            >
              <Checkbox
                :input-id="`evt-${evt.key}`"
                :model-value="selectedEventTypes.includes(evt.key)"
                :binary="true"
                @update:model-value="toggleEventType(evt.key)"
              />
              <label :for="`evt-${evt.key}`" class="cursor-pointer text-sm">{{ evt.label }}</label>
            </div>
          </div>
        </div>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" text @click="showEndpointDialog = false" />
          <Button
            :label="editingEndpoint ? $t('button.update') : $t('button.create')"
            type="submit"
            :loading="endpointSaving"
          />
        </div>
      </form>
    </Dialog>

    <!-- 署名用の鍵（作成した直後だけ） -->
    <Dialog
      v-model:visible="showSecretDialog"
      :header="$t('webhook.outgoing.secret_title')"
      :style="{ width: '500px' }"
      :breakpoints="{ '640px': '92vw' }"
      modal
      :closable="false"
      :close-on-escape="false"
    >
      <div class="flex flex-col gap-4">
        <Message severity="warn" :closable="false">
          {{ $t('webhook.outgoing.secret_warning') }}
        </Message>
        <p class="text-sm">{{ $t('webhook.outgoing.secret_purpose') }}</p>
        <div class="flex items-center gap-2">
          <code class="min-w-0 flex-1 break-all rounded bg-surface-100 px-3 py-2 text-sm dark:bg-surface-800">
            {{ issuedSecret }}
          </code>
          <Button
            icon="pi pi-copy"
            severity="secondary"
            :aria-label="$t('webhook.outgoing.secret_copy')"
            @click="copySecret"
          />
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.close')" @click="showSecretDialog = false" />
      </template>
    </Dialog>
  </div>
</template>
