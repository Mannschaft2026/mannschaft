<script setup lang="ts">
import { resolveParkingErrorKey } from '~/composables/parking/parkingErrors'
import { useParkingSettingsApi } from '~/composables/parking/useParkingSettingsApi'
import type { ParkingSettingsResponse } from '~/types/parking'

/**
 * 駐車場設定（スコープ単位）。現在は「来客予約」グループの本人チェックイン・完了の可否だけを扱う（CMP-261209-0440）。
 *
 * 表示は管理者（ADMIN / MANAGE_PARKING 保有者）向けに親が出し分ける。認可は BE が守る。
 * PUT は既存項目を null で上書きしてしまうため、取得した現在値をそのまま添えて送る。
 */
const props = defineProps<{
  scopeType: 'team' | 'organization'
  scopeId: string
}>()

const { t } = useI18n()
const notification = useNotification()
const { handleApiError } = useErrorHandler()
const { getParkingSettings, updateParkingSettings } = useParkingSettingsApi()

const settings = ref<ParkingSettingsResponse | null>(null)
const selfCheckInAllowed = ref(true)
const loading = ref(false)
const loadError = ref<unknown>(null)
const saving = ref(false)

const dirty = computed(
  () => settings.value != null && settings.value.visitorSelfCheckInAllowed !== selfCheckInAllowed.value,
)

function apply(data: ParkingSettingsResponse) {
  settings.value = data
  selfCheckInAllowed.value = data.visitorSelfCheckInAllowed
}

async function load() {
  loading.value = true
  loadError.value = null
  try {
    const res = await getParkingSettings(props.scopeType, props.scopeId)
    apply(res.data)
  } catch (e) {
    loadError.value = e
  } finally {
    loading.value = false
  }
}

async function save() {
  const current = settings.value
  if (!current) return
  saving.value = true
  try {
    const res = await updateParkingSettings(props.scopeType, props.scopeId, {
      maxSpacesPerUser: current.maxSpacesPerUser,
      maxVisitorReservationsPerDay: current.maxVisitorReservationsPerDay,
      visitorReservationMaxDaysAhead: current.visitorReservationMaxDaysAhead,
      visitorReservationRequiresApproval: current.visitorReservationRequiresApproval,
      visitorSelfCheckInAllowed: selfCheckInAllowed.value,
    })
    apply(res.data)
    notification.success(t('parking.settings.saved'))
  } catch (e) {
    const key = resolveParkingErrorKey(e)
    if (key) notification.error(t('dialog.error'), t(key))
    else handleApiError(e)
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div data-testid="parking-settings">
    <PageLoading v-if="loading && !settings" />
    <DashboardErrorState v-else-if="loadError && !settings" :error="loadError" @retry="load" />
    <template v-else-if="settings">
      <fieldset class="space-y-3">
        <legend class="mb-2 font-medium">{{ t('parking.settings.visitorGroup') }}</legend>
        <div class="flex items-start justify-between gap-4">
          <div>
            <label for="parking-visitor-self-check-in" class="font-medium">
              {{ t('parking.settings.visitorSelfCheckInAllowed') }}
            </label>
            <p class="text-sm text-surface-500">{{ t('parking.settings.visitorSelfCheckInAllowedHint') }}</p>
          </div>
          <ToggleSwitch
            v-model="selfCheckInAllowed"
            input-id="parking-visitor-self-check-in"
            data-testid="parking-visitor-self-check-in"
          />
        </div>
      </fieldset>
      <div class="mt-4 flex justify-end">
        <Button
          :label="t('parking.settings.save')"
          icon="pi pi-check"
          :loading="saving"
          :disabled="!dirty || saving"
          data-testid="parking-settings-save"
          @click="save"
        />
      </div>
    </template>
  </div>
</template>
