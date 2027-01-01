<script setup lang="ts">
import type { PublicEventResponse } from '~/types/public'
import { absMillisOf, MINUTES_PER_DAY, ordinalToDate } from '~/utils/calendarWeek'
import { formatNumericLocalDate, parseInstantStrict, spacedRangeSeparator } from '~/utils/localDate'

/**
 * F19.1 公開イベントカード（公開チーム・組織ページの「行事」タブの一覧用）。
 *
 * 開催日・会場・説明は BE が返さないことがある（予定の公開範囲がイベントより狭い等）。無い欄は出さない。
 */
const props = defineProps<{ event: PublicEventResponse }>()

const { locale } = useI18n()
const { formatDate } = useDatetime()

const MS_PER_DAY = MINUTES_PER_DAY * 60_000

/** 終日予定の暦日。カレンダーと同じく応答の壁時計の日付をそのまま使い、タイムゾーンでずらさない。 */
function formatWallDay(ymd: string): string {
  return formatNumericLocalDate(ymd, locale.value)
}

/**
 * 開催日（同日なら単日）。終了はカレンダー（eventDayOccupancy）・予定フォームと同じく排他的に扱い、
 * 0:00 ちょうどの終了は前日までとする。1つの文字列にまとめ、SSR と端末で要素の有無が変わらないようにする。
 */
const dateLabel = computed(() => {
  const { startAt, endAt, allDay } = props.event
  const start = parseInstantStrict(startAt)
  if (!startAt || !start) return ''
  const first = allDay ? formatWallDay(startAt.slice(0, 10)) : formatDate(startAt)

  const end = parseInstantStrict(endAt)
  if (!endAt || !end || end <= start) return first
  const last = allDay
    ? formatWallDay(ordinalToDate(Math.floor((absMillisOf(endAt) - 1) / MS_PER_DAY)))
    : formatDate(new Date(end.getTime() - 1).toISOString())
  return first === last ? first : `${first}${spacedRangeSeparator(locale.value)}${last}`
})
</script>

<template>
  <div
    data-testid="public-event-item"
    class="rounded-lg border border-surface-200 p-4 dark:border-surface-700"
  >
    <h3 class="text-base font-semibold">{{ event.title }}</h3>
    <div
      v-if="dateLabel || event.venueName || event.venueAddress"
      class="mt-1 flex flex-wrap gap-x-4 gap-y-1 text-xs text-surface-500"
    >
      <span v-if="dateLabel" data-testid="public-event-date">{{ dateLabel }}</span>
      <span v-if="event.venueName" data-testid="public-event-venue">{{ event.venueName }}</span>
      <span v-if="event.venueAddress" data-testid="public-event-address">{{ event.venueAddress }}</span>
    </div>
    <p v-if="event.summary" class="mt-2 text-sm" data-testid="public-event-summary">{{ event.summary }}</p>
  </div>
</template>
