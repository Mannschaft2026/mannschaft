<script setup lang="ts">
import type { ServiceRecordSettings } from '~/types/service'
import { isUnknownWriteOutcome } from '~/utils/loadError'

/** サービス履歴の共有設定（本人に記録を見せるか）の区画。設定の取得は画面側が行う。 */
const props = defineProps<{
  teamSlug: string
  /** 今の設定。未取得・取得失敗なら null */
  settings: ServiceRecordSettings | null
  failed: boolean
  error?: unknown
}>()
const emit = defineEmits<{
  /** 設定を読み込み直してほしい（再試行のとき・保存の成否が分からないとき。値は未取得に戻る） */
  reload: []
  /** 今の表示のまま設定を取り直してほしい（保存を拒否されたとき） */
  refresh: []
  /** 保存を始める（これより前に始めた取得の応答は古い） */
  saving: []
  updated: [settings: ServiceRecordSettings]
}>()

const { t } = useI18n()
const { updateSettings } = useServiceRecordApi()
const notification = useNotification()

const savedValue = computed(() => props.settings?.isDashboardEnabled ?? false)
/** スイッチの見た目。ToggleSwitch は自分でも値を持つので、取り消し・失敗のときは保存済みの値へ明示的に戻す。 */
const shown = ref(savedValue.value)
const confirmVisible = ref(false)
watch(savedValue, (value) => {
  shown.value = value
  // 確認している間に、別のタブなどで有効になったと分かった。確かめることがもう無い
  if (value) confirmVisible.value = false
})
const saving = ref(false)

const TOGGLE_ID = 'service-record-share-toggle'
const DESCRIPTION_ID = 'service-record-share-description'
/** 設定の取り直しでスイッチが作り直された後、フォーカスをスイッチへ戻すか。 */
let restoreFocus = false
watch(() => props.settings, (settings) => {
  if (settings === null || !restoreFocus) return
  restoreFocus = false
  // 取り直す間に利用者が別の場所へ移っていたら、引き戻さない（閉じかけの確認ダイアログに残っている分は除く）
  const active = document.activeElement
  if (active && active !== document.body && !active.closest('[data-testid="service-record-share-confirm"]')) return
  document.getElementById(TOGGLE_ID)?.focus()
}, { flush: 'post' })

/** 送信中の操作を止める。disabled にするとフォーカスが外れるため使わない。 */
function blockWhileSaving(event: Event) {
  if (saving.value) event.preventDefault()
}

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
  emit('saving')
  try {
    const res = await updateSettings(props.teamSlug, { isDashboardEnabled })
    emit('updated', res.data)
    notification.success(t(isDashboardEnabled ? 'teamBusiness.service_record.share.enabled' : 'teamBusiness.service_record.share.disabled'))
  } catch (e) {
    shown.value = savedValue.value
    if (isUnknownWriteOutcome(e)) {
      // サーバーでは保存が済んでいるかもしれない。失敗と断定せず、実際の値を取り直す
      notification.error(t('teamBusiness.service_record.share.update_unconfirmed'))
      restoreFocus = true
      emit('reload')
    } else {
      // 保存を始めたときに捨てた取得が、別のタブの変更を運んでいたかもしれない
      notification.error(t('teamBusiness.service_record.share.update_failed'))
      emit('refresh')
    }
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
      @retry="emit('reload')"
    />
    <div v-else-if="settings === null" class="flex justify-center py-2">
      <LoadingBounce />
    </div>
    <template v-else>
      <div class="flex items-center justify-between gap-4">
        <label :for="TOGGLE_ID" class="flex min-h-11 min-w-0 flex-1 items-center text-sm font-medium">
          {{ $t('teamBusiness.service_record.share.toggle') }}
        </label>
        <i v-if="saving" class="pi pi-spin pi-spinner text-surface-400" aria-hidden="true" data-testid="service-record-share-saving" />
        <ToggleSwitch
          :model-value="shown"
          :input-id="TOGGLE_ID"
          :readonly="saving"
          :pt="{ input: { 'aria-describedby': DESCRIPTION_ID, 'aria-disabled': saving } }"
          class="shrink-0"
          :class="{ 'opacity-60': saving }"
          data-testid="service-record-share-toggle"
          @click.capture="blockWhileSaving"
          @update:model-value="onToggle"
        />
      </div>
      <p :id="DESCRIPTION_ID" class="text-xs text-surface-500 dark:text-surface-400">{{ $t('teamBusiness.service_record.share.description') }}</p>
    </template>

    <Dialog
      :visible="confirmVisible"
      modal
      :closable="!saving"
      :close-on-escape="!saving"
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
