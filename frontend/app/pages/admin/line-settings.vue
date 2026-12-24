<script setup lang="ts">
import { adminScopePageKey } from '~/composables/useAdminScopePageKey'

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

interface LineConfig {
  id: number
  channelId: string
  webhookSecret: string | null
  botUserId: string | null
  isActive: boolean
  notificationEnabled: boolean
}

const config = ref<LineConfig | null>(null)
const loading = ref(true)
const saving = ref(false)
const form = ref({
  channelId: '',
  channelSecret: '',
  channelAccessToken: '',
  webhookSecret: '',
  notificationEnabled: true,
})

/** 空欄（空白だけを含む）は未入力として扱う。 */
const entered = (value: string) => (value.trim() === '' ? undefined : value)

// 新規作成は4欄すべて必須（BE の @NotBlank）。更新で空欄の秘密情報は送らず、BE が保存済みの値を保つ。
const canSave = computed(() => {
  const { channelId, channelSecret, channelAccessToken, webhookSecret } = form.value
  const required = config.value ? [channelId] : [channelId, channelSecret, channelAccessToken, webhookSecret]
  return required.every((value) => entered(value) !== undefined)
})

async function load() {
  loading.value = true
  try {
    const res = await getConfig(scopeType.value, scopeId.value)
    config.value = res.data as unknown as LineConfig
    if (config.value) {
      form.value = {
        channelId: config.value.channelId,
        channelSecret: '',
        channelAccessToken: '',
        webhookSecret: '',
        notificationEnabled: config.value.notificationEnabled,
      }
    }
  } catch {
    config.value = null
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!canSave.value) return
  saving.value = true
  try {
    if (config.value) {
      await updateConfig(scopeType.value, scopeId.value, {
        channelId: form.value.channelId,
        channelSecret: entered(form.value.channelSecret),
        channelAccessToken: entered(form.value.channelAccessToken),
        webhookSecret: entered(form.value.webhookSecret),
        notificationEnabled: form.value.notificationEnabled,
      })
    } else {
      await createConfig(scopeType.value, scopeId.value, {
        channelId: form.value.channelId,
        channelSecret: form.value.channelSecret,
        channelAccessToken: form.value.channelAccessToken,
        webhookSecret: form.value.webhookSecret,
        notificationEnabled: form.value.notificationEnabled,
      })
    }
    success(t('admin_scope.line_settings.saved'))
    await load()
  } catch {
    showError(t('admin_scope.line_settings.save_failed'))
  } finally {
    saving.value = false
  }
}

async function remove() {
  if (!confirm(t('admin_scope.line_settings.delete_confirm'))) return
  try {
    await deleteConfig(scopeType.value, scopeId.value)
    success(t('admin_scope.line_settings.deleted'))
    config.value = null
    form.value = { channelId: '', channelSecret: '', channelAccessToken: '', webhookSecret: '', notificationEnabled: true }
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
          <div>
            <label class="mb-1 block text-sm font-medium">
              Webhook Secret
              <span v-if="config" class="ml-1 text-xs text-surface-400">{{ $t('admin_scope.line_settings.only_when_changing') }}</span>
              <span v-else class="text-red-500"> *</span>
            </label>
            <InputText v-model="form.webhookSecret" type="password" class="w-full" />
          </div>
        </div>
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
