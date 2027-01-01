<script setup lang="ts">
import { z } from 'zod'
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'
import { webhookErrorMessage } from '~/utils/webhookErrorMessage'
import { datePickerInputDescription, useDatePickerManualValidation } from '~/composables/useDatePickerManualValidation'
import type { ApiKeyIssuedResponse, ApiKeyResponse, ApiKeyScopePermission } from '~/types/webhook'

const props = defineProps<{
  scopeType: 'ORGANIZATION' | 'TEAM'
  scopeId: string
}>()

const { t } = useI18n()
const webhookApi = useWebhookApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { success, error: showError } = useNotification()
const { formatDate } = useDatetime()

const SCOPE_PERMISSIONS = computed<{ value: ApiKeyScopePermission; label: string }[]>(() => [
  { value: 'READ_ONLY', label: t('webhook.api_key.read_only') },
  { value: 'READ_WRITE', label: t('webhook.api_key.read_write') },
])
function scopePermissionLabel(value: ApiKeyScopePermission) {
  return SCOPE_PERMISSIONS.value.find((p) => p.value === value)?.label
}

// ===== API キー =====
const apiKeys = ref<ApiKeyResponse[]>([])
const apiKeysLoading = ref(false)
const showApiKeyDialog = ref(false)
const showApiKeyResult = ref(false)
const issuedApiKey = ref<ApiKeyIssuedResponse | null>(null)
const apiKeySaving = ref(false)
const apiKeyDeleting = ref<number | null>(null)
const showDeleteApiKeyConfirm = ref(false)
const deletingApiKey = ref<ApiKeyResponse | null>(null)
const selectedPermission = ref<ApiKeyScopePermission>('READ_ONLY')

const apiKeySchema = z.object({
  name: z
    .string({ error: () => t('webhook.common.name_required') })
    .trim()
    .min(1, { error: () => t('webhook.common.name_required') })
    .max(100, { error: () => t('webhook.common.max_100') }),
  description: z.string().max(500, { error: () => t('webhook.common.max_500') }).optional(),
  expiresAt: z.date().optional().nullable(),
})
type ApiKeyForm = z.infer<typeof apiKeySchema>

const {
  defineField: defineApiKeyField,
  handleSubmit: handleApiKeySubmit,
  resetForm: resetApiKeyForm,
  errors: apiKeyErrors,
} = useForm<ApiKeyForm>({
  validationSchema: toTypedSchema(apiKeySchema),
})

const [akName, akNameAttrs] = defineApiKeyField('name')
const [akDescription, akDescriptionAttrs] = defineApiKeyField('description')
// BE は期限を日本時間の日付で判定するので、端末の時刻帯によらず日本の今日から選べるようにする
const minExpiresAt = ref<Date>()
function japanToday() {
  const today = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Tokyo' }).format(new Date())
  return new Date(`${today}T00:00:00`)
}
const [akExpiresAt, akExpiresAtAttrs] = defineApiKeyField('expiresAt')
const {
  invalid: expiresAtInvalid,
  listeners: expiresAtListeners,
  reset: resetExpiresAtValidation,
} = useDatePickerManualValidation('yy/mm/dd')
/** 手入力した日付が、実在はするが選べる最も早い日より前か */
const expiresAtPast = ref(false)
function onExpiresAtInput(event: Event) {
  const [, y, m, d] = (event.target as HTMLInputElement).value.match(/^(\d{4})\/(\d{1,2})\/(\d{1,2})$/) ?? []
  const typed = new Date(Number(y), Number(m) - 1, Number(d))
  expiresAtPast.value = typed.getMonth() === Number(m) - 1 && minExpiresAt.value !== undefined && typed < minExpiresAt.value
}

async function loadApiKeys() {
  apiKeysLoading.value = true
  try {
    const res = await webhookApi.getApiKeys(props.scopeType, await resolveScopeNumericId(props.scopeType, props.scopeId))
    apiKeys.value = res.data
  } catch {
    showError(t('webhook.api_key.load_failed'))
  } finally {
    apiKeysLoading.value = false
  }
}

function openIssueApiKey() {
  selectedPermission.value = 'READ_ONLY'
  resetApiKeyForm()
  resetExpiresAtValidation()
  minExpiresAt.value = japanToday()
  showApiKeyDialog.value = true
}

const submitApiKey = handleApiKeySubmit(async (values) => {
  if (expiresAtInvalid.value || apiKeySaving.value) return
  apiKeySaving.value = true
  try {
    const { data } = await webhookApi.issueApiKey({
      scopeType: props.scopeType,
      scopeId: await resolveScopeNumericId(props.scopeType, props.scopeId),
      name: values.name,
      description: values.description,
      scopePermission: selectedPermission.value,
      // BE の IssueApiKeyRequest.expiresAt は LocalDate。UTC 基準の toISOString() では日付が 1 日ずれる
      expiresAt: values.expiresAt ? toLocalDateString(values.expiresAt) : undefined,
    })
    issuedApiKey.value = data
    showApiKeyDialog.value = false
    showApiKeyResult.value = true
    await loadApiKeys()
  } catch (error) {
    showError(webhookErrorMessage(error, t('webhook.api_key.issue_failed')))
  } finally {
    apiKeySaving.value = false
  }
})

function onIssueApiKey(event: SubmitEvent) {
  if (expiresAtInvalid.value || apiKeySaving.value) return
  return submitApiKey(event)
}

// 閉じ方（ボタン・Escape）を問わず、閉じたらキーの値を画面に残さない
watch(showApiKeyResult, (visible) => {
  if (!visible) issuedApiKey.value = null
})

function confirmDeleteApiKey(key: ApiKeyResponse) {
  deletingApiKey.value = key
  showDeleteApiKeyConfirm.value = true
}

async function executeDeleteApiKey() {
  if (!deletingApiKey.value) return
  apiKeyDeleting.value = deletingApiKey.value.id
  try {
    await webhookApi.deleteApiKey(deletingApiKey.value.id)
    success(t('webhook.api_key.deleted'))
    showDeleteApiKeyConfirm.value = false
    deletingApiKey.value = null
    await loadApiKeys()
  } catch {
    showError(t('webhook.common.delete_failed'))
  } finally {
    apiKeyDeleting.value = null
  }
}

async function copyToClipboard(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    success(t('webhook.api_key.copied'))
  } catch {
    showError(t('webhook.common.copy_failed'))
  }
}

onMounted(async () => {
  await loadApiKeys()
})
const webhookKeyExpiryDescription = datePickerInputDescription('webhook-key-expiry-error')
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between gap-3">
      <p class="text-sm text-surface-500">{{ $t('webhook.api_key.intro') }}</p>
      <Button :label="$t('webhook.api_key.issue')" icon="pi pi-plus" class="shrink-0 whitespace-nowrap" @click="openIssueApiKey" />
    </div>

    <PageLoading v-if="apiKeysLoading" />

    <div v-else-if="apiKeys.length === 0" class="py-8 text-center text-surface-500">{{ $t('webhook.api_key.empty') }}</div>
    <DataTable v-else :value="apiKeys" data-key="id" striped-rows table-class="whitespace-nowrap">
      <Column :header="$t('webhook.common.name')">
        <template #body="{ data }">
          <div class="min-w-40 whitespace-normal break-words">{{ data.name }}</div>
        </template>
      </Column>
      <Column :header="$t('webhook.api_key.prefix')" style="width: 140px">
        <template #body="{ data }">
          <code class="rounded bg-surface-100 px-2 py-0.5 text-xs dark:bg-surface-800">
            {{ data.keyPrefix }}...
          </code>
        </template>
      </Column>
      <Column :header="$t('webhook.api_key.permission_scope')">
        <template #body="{ data }">
          <Tag :value="scopePermissionLabel(data.scopePermission)" severity="secondary" class="text-xs" />
        </template>
      </Column>
      <Column :header="$t('webhook.api_key.expires_at')" style="width: 130px">
        <template #body="{ data }">
          <span v-if="data.expiresAt" class="text-sm">
            {{ formatDate(data.expiresAt) }}
          </span>
          <span v-else class="text-sm text-surface-400">{{ $t('webhook.api_key.no_expiry') }}</span>
        </template>
      </Column>
      <Column :header="$t('webhook.api_key.last_used')" style="width: 130px">
        <template #body="{ data }">
          <span class="text-sm">
            {{ data.lastUsedAt
              ? formatDate(data.lastUsedAt)
              : $t('webhook.api_key.never_used') }}
          </span>
        </template>
      </Column>
      <Column :header="$t('webhook.common.status')" style="width: 90px">
        <template #body="{ data }">
          <Tag
            :value="data.isActive ? $t('webhook.common.active') : $t('webhook.common.inactive')"
            :severity="data.isActive ? 'success' : 'secondary'"
          />
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 100px">
        <template #body="{ data }">
          <div class="w-max">
            <Button :label="$t('button.delete')" size="small" severity="danger" text @click="confirmDeleteApiKey(data)" />
          </div>
        </template>
      </Column>
    </DataTable>

    <!-- APIキー発行ダイアログ -->
    <Dialog
      v-model:visible="showApiKeyDialog"
      :header="$t('webhook.api_key.issue_title')"
      :style="{ width: '560px' }"
      :breakpoints="{ '640px': '92vw' }"
      modal
    >
      <form class="flex flex-col gap-4" @submit.prevent="onIssueApiKey">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.common.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="akName" v-bind="akNameAttrs" class="w-full" :placeholder="$t('webhook.api_key.name_placeholder')" />
          <p v-if="apiKeyErrors.name" class="mt-1 text-xs text-red-500">{{ apiKeyErrors.name }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.common.description') }}</label>
          <Textarea v-model="akDescription" v-bind="akDescriptionAttrs" class="w-full" rows="2" />
          <p v-if="apiKeyErrors.description" class="mt-1 text-xs text-red-500">{{ apiKeyErrors.description }}</p>
        </div>
        <div>
          <p id="api-key-permission-label" class="mb-2 text-sm font-medium">
            {{ $t('webhook.api_key.permission_scope') }} <span class="text-red-500">*</span>
          </p>
          <div
            role="radiogroup"
            aria-labelledby="api-key-permission-label"
            class="flex flex-wrap gap-4 rounded-lg border border-surface-300 p-3 dark:border-surface-700"
          >
            <div
              v-for="perm in SCOPE_PERMISSIONS"
              :key="perm.value"
              class="flex items-center gap-2"
            >
              <RadioButton
                v-model="selectedPermission"
                :input-id="`perm-${perm.value}`"
                name="api-key-scope-permission"
                :value="perm.value"
              />
              <label :for="`perm-${perm.value}`" class="cursor-pointer text-sm">{{ perm.label }}</label>
            </div>
          </div>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.api_key.expires_at_optional') }}</label>
          <DatePicker
            v-model="akExpiresAt"
            v-bind="akExpiresAtAttrs"
            :invalid="expiresAtInvalid || Boolean(apiKeyErrors.expiresAt)"
            :pt="webhookKeyExpiryDescription"
            date-format="yy/mm/dd"
            class="w-full"
            show-icon
            :min-date="minExpiresAt"
            v-on="expiresAtListeners"
            @input="onExpiresAtInput"
          />
          <small v-if="expiresAtInvalid" id="webhook-key-expiry-error" class="text-sm text-red-600" role="alert">
            {{ $t(expiresAtPast ? 'webhook.api_key.expires_at_past' : 'common.dateInputInvalid') }}
          </small>
        </div>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" text @click="showApiKeyDialog = false" />
          <Button :label="$t('webhook.api_key.issue')" type="submit" :loading="apiKeySaving" />
        </div>
      </form>
    </Dialog>

    <!-- APIキー発行結果モーダル -->
    <Dialog
      v-model:visible="showApiKeyResult"
      :header="$t('webhook.api_key.issued_title')"
      :style="{ width: '500px' }"
      :breakpoints="{ '640px': '92vw' }"
      modal
      :closable="false"
      :close-on-escape="false"
    >
      <div class="flex flex-col gap-4">
        <Message severity="warn" :closable="false">
          {{ $t('webhook.api_key.issued_warning') }}
        </Message>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.api_key.api_key') }}</label>
          <div class="flex items-center gap-2">
            <code class="flex-1 break-all rounded bg-surface-100 px-3 py-2 text-sm dark:bg-surface-800">
              {{ issuedApiKey?.rawKey }}
            </code>
            <Button
              icon="pi pi-copy"
              :aria-label="$t('webhook.api_key.copy')"
              severity="secondary"
              @click="copyToClipboard(issuedApiKey?.rawKey ?? '')"
            />
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.close')" @click="showApiKeyResult = false" />
      </template>
    </Dialog>

    <!-- APIキー削除確認 -->
    <Dialog
      v-model:visible="showDeleteApiKeyConfirm"
      :header="$t('webhook.api_key.delete_title')"
      :style="{ width: '400px' }"
      :breakpoints="{ '640px': '92vw' }"
      modal
    >
      <i18n-t keypath="webhook.api_key.delete_confirm" tag="p" class="mb-4" scope="global">
        <template #name>
          <strong>{{ deletingApiKey?.name }}</strong>
        </template>
      </i18n-t>
      <div class="flex justify-end gap-2">
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showDeleteApiKeyConfirm = false" />
        <Button
          :label="$t('button.delete')"
          severity="danger"
          :loading="apiKeyDeleting !== null"
          @click="executeDeleteApiKey"
        />
      </div>
    </Dialog>
  </div>
</template>
