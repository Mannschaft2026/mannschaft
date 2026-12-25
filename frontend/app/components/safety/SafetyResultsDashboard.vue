<script setup lang="ts">
import type { SafetyCheckResults, SafetyUnrespondedUser } from '~/types/safety'
import { isSafetyResponseStatus, safetyResponseRate, safetyStatusSeverity } from '~/utils/safetyCheck'

/** 管理者向けの集計結果（件数・回答一覧・未回答者）。取得は親の SafetyCheckDetail が行う。 */
const props = defineProps<{
  results: SafetyCheckResults
  unresponded: SafetyUnrespondedUser[]
}>()

const { formatDateTime } = useDatetime()
const { t } = useI18n()

/** 退会して個人情報を消した人は displayName が空で返るので、退会済みと分かる名前にする。 */
const nameOf = (user: { displayName: string }) => user.displayName || t('confirmable.withdrawn_user')

const rate = computed(() => safetyResponseRate(props.results.respondedCount, props.results.totalTargetCount))
</script>

<template>
  <div class="space-y-6">
    <div class="grid grid-cols-2 gap-4 md:grid-cols-5">
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600" data-testid="safety-result-rate">
        <p class="text-2xl font-bold text-primary">{{ rate }}%</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.results.rate') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600" data-testid="safety-result-safe">
        <p class="text-2xl font-bold text-green-600">{{ results.safeCount }}</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.response.SAFE') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600" data-testid="safety-result-need-support">
        <p class="text-2xl font-bold text-red-600">{{ results.needSupportCount }}</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.response.NEED_SUPPORT') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600" data-testid="safety-result-other">
        <p class="text-2xl font-bold text-yellow-600">{{ results.otherCount }}</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.response.OTHER') }}</p>
      </div>
      <div class="rounded-lg border border-surface-300 p-3 text-center dark:border-surface-600" data-testid="safety-result-unresponded">
        <p class="text-2xl font-bold text-surface-400">{{ results.unrespondedCount }}</p>
        <p class="text-xs text-surface-500">{{ $t('safetyCheck.results.unresponded') }}</p>
      </div>
    </div>

    <div data-testid="safety-result-responses">
      <h3 class="mb-2 text-sm font-semibold">{{ $t('safetyCheck.results.responses') }}</h3>
      <p v-if="results.responses.length === 0" class="text-sm text-surface-500">{{ $t('safetyCheck.results.empty') }}</p>
      <ul v-else class="space-y-2">
        <li
          v-for="res in results.responses"
          :key="res.id"
          class="flex items-start gap-3 rounded-lg border border-surface-300 p-3 dark:border-surface-600"
        >
          <Avatar
            :image="res.avatarUrl ?? undefined"
            :label="res.avatarUrl ? undefined : nameOf(res).charAt(0)"
            shape="circle"
            class="shrink-0"
          />
          <div class="min-w-0 flex-1">
            <p class="break-words text-sm font-medium">{{ nameOf(res) }}</p>
            <p v-if="res.message" class="whitespace-pre-wrap break-words text-sm">{{ res.message }}</p>
            <p class="text-xs text-surface-500">{{ formatDateTime(res.respondedAt) }}</p>
          </div>
          <Tag
            class="shrink-0"
            :value="isSafetyResponseStatus(res.status) ? $t(`safetyCheck.response.${res.status}`) : res.status"
            :severity="safetyStatusSeverity(res.status)"
            rounded
          />
        </li>
      </ul>
    </div>

    <div v-if="unresponded.length > 0" data-testid="safety-result-unresponded-users">
      <h3 class="mb-2 text-sm font-semibold text-red-600">
        {{ $t('safetyCheck.results.unresponded_count', { count: unresponded.length }) }}
      </h3>
      <ul class="flex flex-wrap gap-2">
        <li
          v-for="member in unresponded"
          :key="member.userId"
          class="flex max-w-full items-center gap-2 rounded-full bg-red-50 px-3 py-1 dark:bg-red-900/20"
        >
          <Avatar
            :image="member.avatarUrl ?? undefined"
            :label="member.avatarUrl ? undefined : nameOf(member).charAt(0)"
            shape="circle"
            size="small"
            class="shrink-0"
          />
          <span class="min-w-0 break-words text-sm">{{ nameOf(member) }}</span>
        </li>
      </ul>
    </div>
  </div>
</template>
