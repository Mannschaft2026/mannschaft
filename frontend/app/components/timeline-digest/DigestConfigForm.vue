<script setup lang="ts">
import {
  buildDigestConfigRequest,
  defaultDigestConfigForm,
  digestConfigFormFromResponse,
  validateDigestConfigForm,
} from '~/utils/digestConfigForm'

const props = defineProps<{
  scopeType: 'ORGANIZATION' | 'TEAM'
  scopeId: number
}>()

const { getConfig, updateConfig } = useTimelineDigestApi()
const notification = useNotification()
const { t } = useI18n()

const loading = ref(false)
const saving = ref(false)
const loadFailed = ref(false)
const form = ref(defaultDigestConfigForm())
const errors = ref({ time: false, day: false })

const isManual = computed(() => form.value.scheduleType === 'MANUAL')

const styleOptions = computed(() => [
  { label: t('timeline_digest.style_summary'), value: 'SUMMARY' },
  { label: t('timeline_digest.style_narrative'), value: 'NARRATIVE' },
  { label: t('timeline_digest.style_highlights'), value: 'HIGHLIGHTS' },
  { label: t('timeline_digest.style_template'), value: 'TEMPLATE' },
])

const scheduleTypeOptions = computed(() => [
  { label: t('timeline_digest.schedule_manual'), value: 'MANUAL' },
  { label: t('timeline_digest.schedule_daily'), value: 'DAILY' },
  { label: t('timeline_digest.schedule_weekly'), value: 'WEEKLY' },
  { label: t('timeline_digest.schedule_monthly'), value: 'MONTHLY' },
])

/** BE の曜日は 0=日曜〜6=土曜。 */
const dayOptions = computed(() =>
  [0, 1, 2, 3, 4, 5, 6].map((value) => ({ label: t(`timeline_digest.day_${value}`), value })),
)

const supportedTimeZones = Intl.supportedValuesOf('timeZone')
const timeZoneOptions = computed(() =>
  supportedTimeZones.includes(form.value.loadedTimezone)
    ? supportedTimeZones
    : [form.value.loadedTimezone, ...supportedTimeZones],
)

/** 未設定のスコープは 404 DIGEST_014 が返る。これだけが「新規作成」で、他の失敗は取得失敗。 */
function isNotConfigured(error: unknown): boolean {
  const e = error as {
    statusCode?: number
    response?: { status?: number }
    data?: { error?: { code?: string } }
  }
  return (e.statusCode ?? e.response?.status) === 404 && e.data?.error?.code === 'DIGEST_014'
}

async function loadConfig() {
  loading.value = true
  loadFailed.value = false
  try {
    const res = await getConfig(props.scopeType, props.scopeId)
    if (!active) return
    form.value = digestConfigFormFromResponse(res.data)
  } catch (error) {
    if (!active) return
    if (isNotConfigured(error)) {
      form.value = defaultDigestConfigForm()
    } else {
      loadFailed.value = true
    }
  } finally {
    loading.value = false
  }
}

function setTime(value: string | undefined) {
  form.value.time = value ?? ''
  form.value.timeEdited = true
}

async function saveConfig() {
  if (loadFailed.value || form.value.autoTagsInvalid) return
  errors.value = validateDigestConfigForm(form.value)
  if (errors.value.time || errors.value.day) return

  saving.value = true
  const body = buildDigestConfigRequest(props.scopeType, props.scopeId, form.value)
  try {
    await updateConfig(body)
    // 以後の「読み込んだ値」は、いま保存した値になる
    form.value.loadedScheduleTime = body.scheduleTime ?? null
    form.value.loadedIsEnabled = body.isEnabled ?? form.value.loadedIsEnabled
    form.value.timeEdited = form.value.time !== (body.scheduleTime?.slice(0, 5) ?? '')
    notification.success(t('timeline_digest.success_save_config'))
  } catch {
    notification.error(t('timeline_digest.error_save_config'))
  } finally {
    saving.value = false
  }
}

let active = true
onBeforeUnmount(() => {
  active = false
})
onMounted(loadConfig)
</script>

<template>
  <div class="space-y-4">
    <PageLoading v-if="loading" size="32px" />
    <template v-else>
      <div v-if="loadFailed" class="flex flex-col items-start gap-2">
        <p role="alert" class="text-sm text-red-500" data-testid="digest-config-load-error">
          {{ $t('timeline_digest.error_load_config') }}
        </p>
        <Button
          :label="$t('timeline_digest.button_reload')"
          icon="pi pi-refresh"
          severity="secondary"
          data-testid="digest-config-reload"
          @click="loadConfig"
        />
      </div>

      <template v-else>
        <p
          v-if="form.autoTagsInvalid"
          role="alert"
          class="text-sm text-red-500"
          data-testid="digest-config-auto-tag-error"
        >
          {{ $t('timeline_digest.error_invalid_auto_tags') }}
        </p>

        <div class="flex flex-col gap-1">
          <div class="flex items-center justify-between">
            <label for="digest-config-enabled" class="font-medium">{{
              $t('timeline_digest.label_auto_generate')
            }}</label>
            <ToggleSwitch
              input-id="digest-config-enabled"
              :model-value="isManual ? form.loadedIsEnabled : form.isEnabled"
              :disabled="isManual || saving"
              data-testid="digest-config-enabled"
              @update:model-value="form.isEnabled = $event"
            />
          </div>
          <small v-if="isManual" class="text-surface-500" data-testid="digest-config-manual-hint">
            {{ $t('timeline_digest.hint_manual_only') }}
          </small>
        </div>

        <div class="flex flex-col gap-1">
          <label
            id="digest-config-schedule-type-label"
            for="digest-config-schedule-type"
            class="text-sm font-medium"
            >{{ $t('timeline_digest.label_schedule_type') }}</label
          >
          <Select
            v-model="form.scheduleType"
            label-id="digest-config-schedule-type"
            aria-labelledby="digest-config-schedule-type-label"
            :options="scheduleTypeOptions"
            option-label="label"
            option-value="value"
            class="w-full"
            :disabled="saving"
            data-testid="digest-config-schedule-type"
          />
          <small
            v-if="form.scheduleType === 'MONTHLY'"
            class="text-surface-500"
            data-testid="digest-config-monthly-hint"
          >
            {{ $t('timeline_digest.hint_monthly') }}
          </small>
        </div>

        <div v-if="form.scheduleType === 'WEEKLY'" class="flex flex-col gap-1">
          <label
            id="digest-config-day-of-week-label"
            for="digest-config-day-of-week"
            class="text-sm font-medium"
            >{{ $t('timeline_digest.label_day_of_week') }}</label
          >
          <Select
            v-model="form.scheduleDayOfWeek"
            label-id="digest-config-day-of-week"
            aria-labelledby="digest-config-day-of-week-label"
            :options="dayOptions"
            option-label="label"
            option-value="value"
            class="w-full"
            :invalid="errors.day"
            :disabled="saving"
            data-testid="digest-config-day-of-week"
          />
          <small v-if="errors.day" class="text-red-500" data-testid="digest-config-day-error">
            {{ $t('timeline_digest.error_day_required') }}
          </small>
        </div>

        <div v-if="!isManual" class="flex flex-col gap-1">
          <label for="digest-config-time" class="text-sm font-medium">{{
            $t('timeline_digest.label_schedule_time')
          }}</label>
          <InputText
            id="digest-config-time"
            type="time"
            :model-value="form.time"
            class="w-full"
            :invalid="errors.time"
            :disabled="saving"
            data-testid="digest-config-time"
            @update:model-value="setTime"
          />
          <small v-if="errors.time" class="text-red-500" data-testid="digest-config-time-error">
            {{ $t('timeline_digest.error_time_required') }}
          </small>
        </div>

        <div class="flex flex-col gap-1">
          <label
            id="digest-config-timezone-label"
            for="digest-config-timezone"
            class="text-sm font-medium"
            >{{ $t('timeline_digest.label_timezone') }}</label
          >
          <Select
            v-model="form.timezone"
            label-id="digest-config-timezone"
            aria-labelledby="digest-config-timezone-label"
            :options="timeZoneOptions"
            filter
            class="w-full"
            :disabled="saving"
            reset-filter-on-hide
            data-testid="digest-config-timezone"
          />
        </div>

        <div class="flex flex-col gap-1">
          <label
            id="digest-config-style-label"
            for="digest-config-style"
            class="text-sm font-medium"
            >{{ $t('timeline_digest.label_digest_style') }}</label
          >
          <Select
            v-model="form.digestStyle"
            label-id="digest-config-style"
            aria-labelledby="digest-config-style-label"
            :options="styleOptions"
            option-label="label"
            option-value="value"
            :placeholder="$t('timeline_digest.placeholder_select_style')"
            class="w-full"
            :disabled="saving"
            data-testid="digest-config-style"
          />
        </div>
      </template>

      <div class="flex justify-end pt-2">
        <Button
          :label="$t('button.save')"
          icon="pi pi-save"
          :loading="saving"
          :disabled="saving || loadFailed || form.autoTagsInvalid"
          data-testid="digest-config-save"
          @click="saveConfig"
        />
      </div>
    </template>
  </div>
</template>
