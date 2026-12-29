<script setup lang="ts">
import type { ServiceRecordSettings } from '~/types/service'

/** サービス履歴の共有設定（本人に記録を見せるか）の区画。設定の取得は画面側が行う。 */
const props = defineProps<{
  teamSlug: string
  /** 今の設定。未取得・取得失敗なら null */
  settings: ServiceRecordSettings | null
  failed: boolean
  error?: unknown
}>()
const emit = defineEmits<{
  retry: []
  updated: [settings: ServiceRecordSettings]
}>()

const { t } = useI18n()
const { updateSettings } = useServiceRecordApi()
const notification = useNotification()

const savedValue = computed(() => props.settings?.isDashboardEnabled ?? false)
/** スイッチの見た目。ToggleSwitch は自分でも値を持つので、取り消し・失敗のときは保存済みの値へ明示的に戻す。 */
const shown = ref(savedValue.value)
watch(savedValue, (value) => { shown.value = value })

const confirmVisible = ref(false)
const saving = ref(false)

function onToggle(enabled: boolean) {
  if (saving.value) return
  shown.value = enabled
  if (enabled) confirmVisible.value = true
  else void save(false)
}

function onConfirmVisibleChange(visible: boolean) {
  if (visible || saving.value) return
  confirmVisible.value = false
  shown.value = savedValue.value
}

async function save(isDashboardEnabled: boolean) {
  if (saving.value) return
  saving.value = true
  try {
    const res = await updateSettings(props.teamSlug, { isDashboardEnabled })
    emit('updated', res.data)
    notification.success(t(isDashboardEnabled ? 'teamBusiness.service_record.share.enabled' : 'teamBusiness.service_record.share.disabled'))
  } catch {
    shown.value = savedValue.value
    notification.error(t('teamBusiness.service_record.share.update_failed'))
  } finally {
    confirmVisible.value = false
    saving.value = false
  }
}
</script>

<template>
  <SectionCard :title="$t('teamBusiness.service_record.share.title')" data-testid="service-record-share">
    <DashboardErrorState
      v-if="failed"
      :error="error"
      :title="$t('teamBusiness.service_record.share.load_failed')"
      show-retry
      testid="service-record-share-error"
      @retry="emit('retry')"
    />
    <div v-else-if="settings === null" class="flex justify-center py-2">
      <LoadingBounce />
    </div>
    <template v-else>
      <div class="flex items-center justify-between gap-4">
        <label for="service-record-share-toggle" class="flex min-h-11 min-w-0 flex-1 items-center text-sm font-medium">
          {{ $t('teamBusiness.service_record.share.toggle') }}
        </label>
        <ToggleSwitch
          :model-value="shown"
          input-id="service-record-share-toggle"
          :disabled="saving"
          class="shrink-0"
          data-testid="service-record-share-toggle"
          @update:model-value="onToggle"
        />
      </div>
      <p class="text-xs text-surface-500 dark:text-surface-400">{{ $t('teamBusiness.service_record.share.description') }}</p>
    </template>

    <Dialog
      :visible="confirmVisible"
      modal
      :closable="!saving"
      :header="$t('teamBusiness.service_record.share.confirm_title')"
      :style="{ width: '28rem' }"
      :breakpoints="{ '480px': '92vw' }"
      data-testid="service-record-share-confirm"
      @update:visible="onConfirmVisibleChange"
    >
      <p class="text-sm">{{ $t('teamBusiness.service_record.share.confirm_message') }}</p>
      <template #footer>
        <Button :label="$t('button.cancel')" text :disabled="saving" @click="onConfirmVisibleChange(false)" />
        <Button
          :label="$t('teamBusiness.service_record.share.confirm_accept')"
          :loading="saving"
          data-testid="service-record-share-confirm-accept"
          @click="save(true)"
        />
      </template>
    </Dialog>
  </SectionCard>
</template>
