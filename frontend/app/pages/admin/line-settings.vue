<script setup lang="ts">
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'
import type { LineBotConfigResponse } from '~/composables/useLineConfigApi'

// スコープ種別＋ID の組ごとにページを作り直す（旧団体の表示・入力のまま新団体へ保存させない。AC-7 Codex3 P1-b）
definePageMeta({ middleware: ['auth', 'admin-scope-query'], key: adminScopePageKey })

const scopeStore = useScopeStore()
const scopeType = computed(() => scopeStore.current.type as 'team' | 'organization')
const scopeId = computed(() => scopeStore.current.id ?? '')
// 個人スコープは対象外。scopeId が確定せず load() が走らないため、案内を出してスピナー固着を防ぐ（CMP-260903-1358）。
const isPersonalScope = computed(() => scopeStore.current.type === 'personal')
// checkAdminOrAbove（DEPUTY_ADMIN 以上）要求。直リンク防御（CMP-260917-1351 課題B）。
useAdminScopeGuard('DEPUTY_ADMIN')
const { t } = useI18n()
const { success, error: showError } = useNotification()
const { getConfig, createConfig, updateConfig, deleteConfig } = useLineConfigApi()

const config = ref<LineBotConfigResponse | null>(null)
const loading = ref(true)
const saving = ref(false)
const form = ref({
  channelId: '',
  channelSecret: '',
  channelAccessToken: '',
  notificationEnabled: true,
})

/** 空欄（空白だけを含む）は未入力として扱う。 */
const entered = (value: string) => (value.trim() === '' ? undefined : value)

// 新規作成は3欄すべて必須（BE の @NotBlank）。更新で空欄の秘密情報は送らず、BE が保存済みの値を保つ。
const canSave = computed(() => {
  const { channelId, channelSecret, channelAccessToken } = form.value
  const required = config.value ? [channelId] : [channelId, channelSecret, channelAccessToken]
  return required.every((value) => entered(value) !== undefined)
})

/** 応答の設定を画面へ反映する。秘密情報の欄は空に戻す。 */
function applyConfig(data: LineBotConfigResponse) {
  config.value = data
  form.value = {
    channelId: data.channelId,
    channelSecret: '',
    channelAccessToken: '',
    notificationEnabled: data.notificationEnabled,
  }
}

async function load() {
  loading.value = true
  try {
    const res = await getConfig(scopeType.value, scopeId.value)
    if (res.data) applyConfig(res.data)
    else config.value = null
  } catch {
    config.value = null
  } finally {
    loading.value = false
  }
}

async function save() {
  if (saving.value || !canSave.value) return
  saving.value = true
  try {
    const res = config.value
      ? await updateConfig(scopeType.value, scopeId.value, {
          channelId: form.value.channelId,
          channelSecret: entered(form.value.channelSecret),
          channelAccessToken: entered(form.value.channelAccessToken),
          notificationEnabled: form.value.notificationEnabled,
        })
      : await createConfig(scopeType.value, scopeId.value, {
          channelId: form.value.channelId,
          channelSecret: form.value.channelSecret,
          channelAccessToken: form.value.channelAccessToken,
          notificationEnabled: form.value.notificationEnabled,
        })
    // 作成直後から Webhook URL を見せるため、応答をそのまま反映する（再取得しない）
    applyConfig(res.data)
    success(t('admin_scope.line_settings.saved'))
  } catch {
    showError(t('admin_scope.line_settings.save_failed'))
  } finally {
    saving.value = false
  }
}

async function copyWebhookUrl() {
  if (!config.value) return
  try {
    await navigator.clipboard.writeText(config.value.webhookUrl)
    success(t('admin_scope.line_settings.webhook_url_copied'))
  } catch {
    showError(t('admin_scope.line_settings.webhook_url_copy_failed'))
  }
}

async function remove() {
  if (!confirm(t('admin_scope.line_settings.delete_confirm'))) return
  try {
    await deleteConfig(scopeType.value, scopeId.value)
    success(t('admin_scope.line_settings.deleted'))
    config.value = null
    form.value = { channelId: '', channelSecret: '', channelAccessToken: '', notificationEnabled: true }
  } catch {
    showError(t('admin_scope.line_settings.delete_failed'))
  }
}

watch(scopeId, (v) => { if (v) load() })
onMounted(() => { if (scopeId.value) load() })
</script>

<template>
  <div class="mx-auto max-w-2xl">
    <PageHeader class="md:-mt-1.5" :title="$t('orgSidebar.lineSettings')" :subtitle="$t('integrationSettings.lineSubtitle')">
      <template #actions>
        <div class="flex gap-2">
          <Button v-if="config && !isPersonalScope" :label="$t('button.delete')" severity="danger" outlined size="small" @click="remove" />
          <Button v-if="!isPersonalScope" :label="$t('button.save')" icon="pi pi-check" :loading="saving" :disabled="!canSave" @click="save" />
        </div>
      </template>
    </PageHeader>

    <PersonalScopeUnsupportedNotice v-if="isPersonalScope" />

    <PageLoading v-else-if="loading" />

    <div v-else class="flex flex-col gap-4">
      <!-- 現在の状態 -->
      <div
        v-if="config"
        class="flex items-center gap-2 rounded-lg bg-green-50 px-4 py-3 text-green-700 dark:bg-green-950 dark:text-green-300"
      >
        <i class="pi pi-check-circle" />
        <span class="text-sm font-medium">{{ $t('admin_scope.line_settings.configured', { id: config.channelId }) }}</span>
      </div>

      <!-- API設定 -->
      <SectionCard :title="$t('admin_scope.line_settings.api_settings')">
        <div class="flex flex-col gap-3">
          <div>
            <label class="mb-1 block text-sm font-medium">Channel ID <span class="text-red-500">*</span></label>
            <InputText v-model="form.channelId" class="w-full" placeholder="1234567890" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">
              Channel Secret
              <span v-if="config" class="ml-1 text-xs text-surface-400">{{ $t('admin_scope.line_settings.only_when_changing') }}</span>
              <span v-else class="text-red-500"> *</span>
            </label>
            <InputText v-model="form.channelSecret" type="password" class="w-full" />
          </div>
          <div>
            <label class="mb-1 block text-sm font-medium">
              Channel Access Token
              <span v-if="config" class="ml-1 text-xs text-surface-400">{{ $t('admin_scope.line_settings.only_when_changing') }}</span>
              <span v-else class="text-red-500"> *</span>
            </label>
            <InputText v-model="form.channelAccessToken" type="password" class="w-full" />
          </div>
        </div>
      </SectionCard>

      <!-- Webhook URL（BE が作る。LINE Developers へ貼る） -->
      <SectionCard title="Webhook URL">
        <div v-if="config" class="flex flex-col gap-2">
          <div class="flex items-center gap-2">
            <InputText
              :model-value="config.webhookUrl"
              readonly
              class="w-full"
              aria-label="Webhook URL"
              data-testid="line-webhook-url"
              @focus="($event.target as HTMLInputElement).select()"
            />
            <Button
              :label="$t('admin_scope.line_settings.webhook_url_copy')"
              icon="pi pi-copy"
              size="small"
              class="shrink-0"
              @click="copyWebhookUrl"
            />
          </div>
          <p class="text-xs text-surface-500">{{ $t('admin_scope.line_settings.webhook_url_hint') }}</p>
        </div>
        <p v-else class="text-sm text-surface-500">{{ $t('admin_scope.line_settings.webhook_url_after_save') }}</p>
      </SectionCard>

      <!-- 通知設定 -->
      <SectionCard :title="$t('admin_scope.line_settings.notification_settings')">
        <div class="flex items-center justify-between">
          <span class="text-sm">{{ $t('admin_scope.line_settings.notification_enabled') }}</span>
          <ToggleSwitch v-model="form.notificationEnabled" />
        </div>
      </SectionCard>
    </div>
  </div>
</template>
