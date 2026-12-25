<script setup lang="ts">
import { z } from 'zod'
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'
import { datePickerInputDescription, useDatePickerManualValidation } from '~/composables/useDatePickerManualValidation'
import type { ApiKeyResponse, ApiKeyIssueResult } from '~/types/webhook'

const props = defineProps<{
  scopeType: 'ORGANIZATION' | 'TEAM'
  scopeId: string
}>()

const { t } = useI18n()
const webhookApi = useWebhookApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { success, error: showError } = useNotification()
const { formatDate } = useDatetime()

const API_KEY_PERMISSIONS = computed(() => [
  { key: 'read:members', label: t('webhook.api_key.read_members') },
  { key: 'write:members', label: t('webhook.api_key.write_members') },
  { key: 'read:schedule', label: t('webhook.api_key.read_schedule') },
  { key: 'write:schedule', label: t('webhook.api_key.write_schedule') },
  { key: 'read:posts', label: t('webhook.api_key.read_posts') },
  { key: 'write:posts', label: t('webhook.api_key.write_posts') },
  { key: 'read:payments', label: t('webhook.api_key.read_payments') },
  { key: 'write:payments', label: t('webhook.api_key.write_payments') },
])

// ===== API キー =====
const apiKeys = ref<ApiKeyResponse[]>([])
const apiKeysLoading = ref(false)
const showApiKeyDialog = ref(false)
const showApiKeyResult = ref(false)
const issuedApiKey = ref<ApiKeyIssueResult | null>(null)
const apiKeySaving = ref(false)
const apiKeyDeleting = ref<number | null>(null)
const showDeleteApiKeyConfirm = ref(false)
const deletingApiKey = ref<ApiKeyResponse | null>(null)
const selectedPermissions = ref<string[]>([])

const apiKeySchema = z.object({
  name: z
    .string({ error: () => t('webhook.common.name_required') })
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
const [akExpiresAt, akExpiresAtAttrs] = defineApiKeyField('expiresAt')
const {
  invalid: expiresAtInvalid,
  listeners: expiresAtListeners,
  reset: resetExpiresAtValidation,
} = useDatePickerManualValidation('yy/mm/dd')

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
  selectedPermissions.value = []
  resetApiKeyForm()
  resetExpiresAtValidation()
  showApiKeyDialog.value = true
}

function togglePermission(key: string) {
  const idx = selectedPermissions.value.indexOf(key)
  if (idx >= 0) {
    selectedPermissions.value.splice(idx, 1)
  } else {
    selectedPermissions.value.push(key)
  }
}

const submitApiKey = handleApiKeySubmit(async (values) => {
  if (expiresAtInvalid.value || apiKeySaving.value) return
  apiKeySaving.value = true
  try {
    const res = await webhookApi.issueApiKey({
      scopeType: props.scopeType,
      scopeId: await resolveScopeNumericId(props.scopeType, props.scopeId),
      name: values.name,
      description: values.description,
      permissions: selectedPermissions.value,
      // BE の IssueApiKeyRequest.expiresAt は LocalDate。UTC 基準の toISOString() では日付が 1 日ずれる
      expiresAt: values.expiresAt ? toLocalDateString(values.expiresAt) : undefined,
    })
    issuedApiKey.value = res.data
    showApiKeyDialog.value = false
    showApiKeyResult.value = true
    await loadApiKeys()
  } catch {
    showError(t('webhook.api_key.issue_failed'))
  } finally {
    apiKeySaving.value = false
  }
})

function onIssueApiKey(event: SubmitEvent) {
  if (expiresAtInvalid.value || apiKeySaving.value) return
  return submitApiKey(event)
}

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
    <div class="mb-4 flex items-center justify-between">
      <p class="text-sm text-surface-500">{{ $t('webhook.api_key.intro') }}</p>
      <Button :label="$t('webhook.api_key.issue')" icon="pi pi-plus" @click="openIssueApiKey" />
    </div>

    <PageLoading v-if="apiKeysLoading" />

    <DataTable v-else :value="apiKeys" data-key="id" striped-rows>
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('webhook.api_key.empty') }}</div>
      </template>
      <Column field="name" :header="$t('webhook.common.name')" />
      <Column :header="$t('webhook.api_key.prefix')" style="width: 140px">
        <template #body="{ data }">
          <code class="rounded bg-surface-100 px-2 py-0.5 text-xs dark:bg-surface-800">
            {{ data.keyPrefix }}...
          </code>
        </template>
      </Column>
      <Column :header="$t('webhook.api_key.permission_scope')">
        <template #body="{ data }">
          <span v-if="data.permissions.length === 0" class="text-sm text-surface-400">—</span>
          <div v-else class="flex flex-wrap gap-1">
            <Tag
              v-for="scope in data.permissions"
              :key="scope"
              :value="scope"
              severity="secondary"
              class="text-xs"
            />
          </div>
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
          <Button :label="$t('button.delete')" size="small" severity="danger" text @click="confirmDeleteApiKey(data)" />
        </template>
      </Column>
    </DataTable>

    <!-- APIキー発行ダイアログ -->
    <Dialog
      v-model:visible="showApiKeyDialog"
      :header="$t('webhook.api_key.issue_title')"
      :style="{ width: '560px' }"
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
          <label class="mb-2 block text-sm font-medium">{{ $t('webhook.api_key.permission_scope') }}</label>
          <div class="grid grid-cols-2 gap-2 rounded-lg border border-surface-300 p-3 dark:border-surface-700">
            <div
              v-for="perm in API_KEY_PERMISSIONS"
              :key="perm.key"
              class="flex items-center gap-2"
            >
              <Checkbox
                :input-id="`perm-${perm.key}`"
                :model-value="selectedPermissions.includes(perm.key)"
                :binary="true"
                @update:model-value="togglePermission(perm.key)"
              />
              <label :for="`perm-${perm.key}`" class="cursor-pointer text-sm">{{ perm.label }}</label>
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
            :min-date="new Date()"
            v-on="expiresAtListeners"
          />
          <small v-if="expiresAtInvalid" id="webhook-key-expiry-error" class="text-sm text-red-600" role="alert">
            {{ $t('common.dateInputInvalid') }}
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
      modal
      :closable="false"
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
              severity="secondary"
              @click="copyToClipboard(issuedApiKey?.rawKey ?? '')"
            />
          </div>
        </div>
      </div>
      <template #footer>
        <Button :label="$t('button.close')" @click="showApiKeyResult = false; issuedApiKey = null" />
      </template>
    </Dialog>

    <!-- APIキー削除確認 -->
    <Dialog
      v-model:visible="showDeleteApiKeyConfirm"
      :header="$t('webhook.api_key.delete_title')"
      :style="{ width: '400px' }"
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
