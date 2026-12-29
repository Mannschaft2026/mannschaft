<script setup lang="ts">
import { z } from 'zod'
import { useForm } from 'vee-validate'
import { toTypedSchema } from '~/utils/toTypedSchema'
import type { IncomingWebhook } from '~/types/webhook'

const props = defineProps<{
  scopeType: 'ORGANIZATION' | 'TEAM'
  scopeId: string
}>()

const { t } = useI18n()
const webhookApi = useWebhookApi()
const { resolveScopeNumericId } = useScopeNumericId()
const { success, error: showError } = useNotification()
const { formatDate } = useDatetime()

// ===== 受信Webhook =====
const incomingWebhooks = ref<IncomingWebhook[]>([])
const incomingLoading = ref(false)
const showIncomingDialog = ref(false)
const incomingTokenVisible = ref<Record<number, boolean>>({})
const incomingDeleting = ref<number | null>(null)
const showDeleteIncomingConfirm = ref(false)
const deletingIncoming = ref<IncomingWebhook | null>(null)

const incomingSchema = z.object({
  name: z
    .string({ error: () => t('webhook.common.name_required') })
    .trim()
    .min(1, { error: () => t('webhook.common.name_required') })
    .max(100, { error: () => t('webhook.common.max_100') }),
  description: z.string().max(500, { error: () => t('webhook.common.max_500') }).optional(),
  allowedIps: z.string().optional(),
})
type IncomingForm = z.infer<typeof incomingSchema>

const {
  defineField: defineIncomingField,
  handleSubmit: handleIncomingSubmit,
  resetForm: resetIncomingForm,
  errors: incomingErrors,
} = useForm<IncomingForm>({
  validationSchema: toTypedSchema(incomingSchema),
})

const [inName, inNameAttrs] = defineIncomingField('name')
const [inDescription, inDescriptionAttrs] = defineIncomingField('description')
const [inAllowedIps, inAllowedIpsAttrs] = defineIncomingField('allowedIps')
const incomingSaving = ref(false)

async function loadIncomingWebhooks() {
  incomingLoading.value = true
  try {
    const res = await webhookApi.getIncomingWebhooks(props.scopeType, await resolveScopeNumericId(props.scopeType, props.scopeId))
    incomingWebhooks.value = res.data
  } catch {
    showError(t('webhook.incoming.load_failed'))
  } finally {
    incomingLoading.value = false
  }
}

function openCreateIncoming() {
  resetIncomingForm()
  showIncomingDialog.value = true
}

const onSaveIncoming = handleIncomingSubmit(async (values) => {
  incomingSaving.value = true
  try {
    const allowedIps = values.allowedIps
      ? values.allowedIps
          .split(',')
          .map((ip) => ip.trim())
          .filter(Boolean)
      : []
    await webhookApi.createIncomingWebhook({
      scopeType: props.scopeType,
      scopeId: await resolveScopeNumericId(props.scopeType, props.scopeId),
      name: values.name,
      description: values.description,
      allowedIps,
    })
    success(t('webhook.incoming.created'))
    showIncomingDialog.value = false
    await loadIncomingWebhooks()
  } catch {
    showError(t('webhook.common.create_failed'))
  } finally {
    incomingSaving.value = false
  }
})

function confirmDeleteIncoming(wh: IncomingWebhook) {
  deletingIncoming.value = wh
  showDeleteIncomingConfirm.value = true
}

async function executeDeleteIncoming() {
  if (!deletingIncoming.value) return
  incomingDeleting.value = deletingIncoming.value.id
  try {
    await webhookApi.deleteIncomingWebhook(deletingIncoming.value.id)
    success(t('webhook.incoming.deleted'))
    showDeleteIncomingConfirm.value = false
    deletingIncoming.value = null
    await loadIncomingWebhooks()
  } catch {
    showError(t('webhook.common.delete_failed'))
  } finally {
    incomingDeleting.value = null
  }
}

function toggleTokenVisibility(id: number) {
  incomingTokenVisible.value[id] = !incomingTokenVisible.value[id]
}

function maskToken(token: string) {
  return token.slice(0, 6) + '••••••••••••'
}

async function copyToClipboard(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    success(t('webhook.incoming.copied'))
  } catch {
    showError(t('webhook.common.copy_failed'))
  }
}

onMounted(async () => {
  await loadIncomingWebhooks()
})
</script>

<template>
  <div>
    <div class="mb-4 flex items-center justify-between">
      <p class="text-sm text-surface-500">{{ $t('webhook.incoming.intro') }}</p>
      <Button :label="$t('webhook.common.add')" icon="pi pi-plus" @click="openCreateIncoming" />
    </div>

    <PageLoading v-if="incomingLoading" />

    <DataTable v-else :value="incomingWebhooks" data-key="id" striped-rows>
      <template #empty>
        <div class="py-8 text-center text-surface-500">{{ $t('webhook.incoming.empty') }}</div>
      </template>
      <Column field="name" :header="$t('webhook.common.name')" />
      <Column :header="$t('webhook.incoming.token')">
        <template #body="{ data }">
          <div class="flex items-center gap-2">
            <code class="rounded bg-surface-100 px-2 py-0.5 text-xs dark:bg-surface-800">
              {{ incomingTokenVisible[data.id] ? data.token : maskToken(data.token) }}
            </code>
            <Button
              :icon="incomingTokenVisible[data.id] ? 'pi pi-eye-slash' : 'pi pi-eye'"
              text
              rounded
              size="small"
              @click="toggleTokenVisibility(data.id)"
            />
            <Button
              icon="pi pi-copy"
              text
              rounded
              size="small"
              @click="copyToClipboard(data.token)"
            />
          </div>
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
      <Column :header="$t('webhook.incoming.created_at')" style="width: 120px">
        <template #body="{ data }">
          <span class="text-sm">{{ formatDate(data.createdAt) }}</span>
        </template>
      </Column>
      <Column :header="$t('label.actions')" style="width: 100px">
        <template #body="{ data }">
          <Button :label="$t('button.delete')" size="small" severity="danger" text @click="confirmDeleteIncoming(data)" />
        </template>
      </Column>
    </DataTable>

    <!-- 受信Webhook作成ダイアログ -->
    <Dialog
      v-model:visible="showIncomingDialog"
      :header="$t('webhook.incoming.create_title')"
      :style="{ width: '480px' }"
      modal
    >
      <form class="flex flex-col gap-4" @submit.prevent="onSaveIncoming">
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.common.name') }} <span class="text-red-500">*</span></label>
          <InputText v-model="inName" v-bind="inNameAttrs" class="w-full" :placeholder="$t('webhook.incoming.name_placeholder')" />
          <p v-if="incomingErrors.name" class="mt-1 text-xs text-red-500">{{ incomingErrors.name }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.common.description') }}</label>
          <Textarea v-model="inDescription" v-bind="inDescriptionAttrs" class="w-full" rows="2" />
          <p v-if="incomingErrors.description" class="mt-1 text-xs text-red-500">{{ incomingErrors.description }}</p>
        </div>
        <div>
          <label class="mb-1 block text-sm font-medium">{{ $t('webhook.incoming.allowed_ips') }}</label>
          <InputText
            v-model="inAllowedIps"
            v-bind="inAllowedIpsAttrs"
            class="w-full"
            placeholder="192.168.1.1, 10.0.0.0/24"
          />
          <p class="mt-1 text-xs text-surface-400">{{ $t('webhook.incoming.allowed_ips_hint') }}</p>
        </div>
        <div class="flex justify-end gap-2">
          <Button :label="$t('button.cancel')" severity="secondary" text @click="showIncomingDialog = false" />
          <Button :label="$t('button.create')" type="submit" :loading="incomingSaving" />
        </div>
      </form>
    </Dialog>

    <!-- 受信Webhook削除確認 -->
    <Dialog
      v-model:visible="showDeleteIncomingConfirm"
      :header="$t('webhook.incoming.delete_title')"
      :style="{ width: '400px' }"
      modal
    >
      <i18n-t keypath="webhook.incoming.delete_confirm" tag="p" class="mb-4" scope="global">
        <template #name>
          <strong>{{ deletingIncoming?.name }}</strong>
        </template>
      </i18n-t>
      <div class="flex justify-end gap-2">
        <Button :label="$t('button.cancel')" severity="secondary" text @click="showDeleteIncomingConfirm = false" />
        <Button
          :label="$t('button.delete')"
          severity="danger"
          :loading="incomingDeleting !== null"
          @click="executeDeleteIncoming"
        />
      </div>
    </Dialog>
  </div>
</template>
