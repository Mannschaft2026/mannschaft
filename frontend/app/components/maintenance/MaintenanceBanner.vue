<script setup lang="ts">
import { isMaintenanceExemptPath } from '~/utils/maintenance'

/**
 * 閲覧のみのバナーと、メンテナンスの予告バナー（F10.1。CMP-261224-2207）。
 *
 * 予告に載せる範囲（開始の24時間前から）はサーバーが決める。画面側は判定し直さず、
 * 取得に失敗し続けても終了時刻を過ぎた予告だけを隠す。
 */
const { status } = useMaintenanceStatus()
const { formatDateTime } = useDatetime()
const { t } = useI18n()

const now = ref(Date.now())
const notices = computed(() =>
  (status.value?.upcoming ?? []).filter((n) => !(Date.parse(n.endsAt ?? '') <= now.value)),
)
const readOnly = computed(() => status.value?.mode === 'READ_ONLY')
const route = useRoute()
// 案内で覆わない画面（管理画面・ログインなど）では、停止中であることをバナーで示す
const stoppedNotice = computed(() => status.value?.mode === 'MAINTENANCE' && isMaintenanceExemptPath(route.path))
const ended = useHasPassed(() => status.value?.endsAt)
const endsAtLabel = computed(() => (ended.value ? '' : formatDateTime(status.value?.endsAt)))

let expiryTimer: ReturnType<typeof setTimeout> | null = null
function scheduleExpiry() {
  if (expiryTimer !== null) clearTimeout(expiryTimer)
  now.value = Date.now()
  const ends = (status.value?.upcoming ?? [])
    .map((n) => Date.parse(n.endsAt ?? ''))
    .filter((time) => time > now.value)
  // setTimeout の上限（約24.8日）を超える値は即時発火になるため、上限で切る
  expiryTimer = ends.length > 0
    ? setTimeout(scheduleExpiry, Math.min(Math.min(...ends) - now.value, 2_147_483_647))
    : null
}
onMounted(() => {
  watch(() => status.value?.upcoming, scheduleExpiry, { immediate: true })
})
onBeforeUnmount(() => {
  if (expiryTimer !== null) clearTimeout(expiryTimer)
})

function modeLabel(mode: string | undefined) {
  if (mode === 'READ_ONLY') return t('maintenance_mode.mode.read_only')
  if (mode === 'MAINTENANCE') return t('maintenance_mode.mode.maintenance')
  return ''
}
</script>

<template>
  <div v-if="stoppedNotice || readOnly || notices.length > 0" class="my-2 flex flex-col gap-2">
    <Message v-if="stoppedNotice" severity="warn" icon="pi pi-wrench" data-testid="maintenance-stopped-banner">
      <div class="min-w-0 [overflow-wrap:anywhere]">
        <p class="font-semibold">{{ $t('maintenance_mode.screen.title') }}</p>
        <p class="text-sm">{{ $t('maintenance_mode.screen.description') }}</p>
        <p v-if="endsAtLabel" class="text-sm" data-allow-mismatch="text">
          {{ $t('maintenance_mode.screen.ends_at', { time: endsAtLabel }) }}
        </p>
      </div>
    </Message>
    <Message v-if="readOnly" severity="warn" icon="pi pi-lock" data-testid="maintenance-read-only-banner">
      <div class="min-w-0 [overflow-wrap:anywhere]">
        <p class="font-semibold">{{ $t('maintenance_mode.banner.read_only') }}</p>
        <p v-if="endsAtLabel" class="text-sm" data-allow-mismatch="text">
          {{ $t('maintenance_mode.screen.ends_at', { time: endsAtLabel }) }}
        </p>
      </div>
    </Message>
    <Message
      v-for="(notice, index) in notices"
      :key="`${notice.startsAt}-${index}`"
      severity="info"
      icon="pi pi-calendar-clock"
      data-testid="maintenance-notice"
    >
      <div class="min-w-0 [overflow-wrap:anywhere]">
        <p class="text-sm">
          {{ $t('maintenance_mode.banner.upcoming') }}
          <span v-if="modeLabel(notice.mode)">({{ modeLabel(notice.mode) }})</span>
        </p>
        <p class="font-semibold">{{ notice.title }}</p>
        <p class="text-sm" data-allow-mismatch="text">
          {{ $t('maintenance_mode.banner.period', {
            start: formatDateTime(notice.startsAt),
            end: formatDateTime(notice.endsAt),
          }) }}
        </p>
        <p v-if="notice.message" class="whitespace-pre-line text-sm">{{ notice.message }}</p>
      </div>
    </Message>
  </div>
</template>
