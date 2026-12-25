<script setup lang="ts">
import type { SafetyCheck, SafetyCheckResults, SafetyUnrespondedUser } from '~/types/safety'

/** 選択中の安否確認 1 件。管理者には集計と操作、対象者には回答欄を出す。 */
const props = defineProps<{
  checkId: number
  scopeType: 'TEAM' | 'ORGANIZATION'
  /** 数値の内部 ID。別のスコープの安否確認をこの画面に出さないための照合に使う。 */
  scopeId: number
  /** スコープの ADMIN / DEPUTY_ADMIN か。偽なら結果 API（403）を呼ばない。 */
  canManage: boolean
  canRespond: boolean
}>()

const emit = defineEmits<{
  /** 回答・終了などで状態が変わった。親は一覧を取り直す。 */
  changed: []
}>()

interface Detail {
  check: SafetyCheck
  results: SafetyCheckResults | null
  unresponded: SafetyUnrespondedUser[]
}

const safetyApi = useSafetyCheckApi()
const notification = useNotification()
const { notifyFailure } = useSafetyCheckFailure()
const { formatDateTime } = useDatetime()
const { t } = useI18n()

const detail = ref<Detail | null>(null)
const loadError = ref<unknown>(null)
const busy = ref<'remind' | 'close' | null>(null)

/** 最後の要求だけを反映する。選択を切り替えたあとに届いた古い応答は捨てる。 */
let requestSeq = 0

async function fetchDetail(checkId: number): Promise<Detail> {
  const [check, results, unresponded] = await Promise.all([
    safetyApi.getSafetyCheck(checkId),
    props.canManage ? safetyApi.getSafetyCheckResults(checkId) : null,
    props.canManage ? safetyApi.getUnresponded(checkId) : null,
  ])
  return { check: check.data, results: results?.data ?? null, unresponded: unresponded?.data ?? [] }
}

/** 表示中の内容は残したまま取り直す（選択の切替では先に reset して読み込み表示にする）。 */
async function load() {
  const seq = ++requestSeq
  try {
    const loaded = await fetchDetail(props.checkId)
    if (seq !== requestSeq) return
    if (loaded.check.scopeType !== props.scopeType || loaded.check.scopeId !== props.scopeId) {
      detail.value = null
      loadError.value = { statusCode: 404 }
      return
    }
    detail.value = loaded
    loadError.value = null
  } catch (error) {
    if (seq !== requestSeq) return
    detail.value = null
    loadError.value = error
    notifyFailure(error, props.canManage ? 'safetyCheck.results.load_failed' : 'safetyCheck.load_failed')
  }
}

function reset() {
  detail.value = null
  loadError.value = null
  return load()
}

async function refresh() {
  emit('changed')
  await load()
}

async function run(kind: 'remind' | 'close', action: () => Promise<unknown>, successKey: string, failureKey: string) {
  if (busy.value) return
  busy.value = kind
  try {
    await action()
    notification.success(t(successKey))
    await refresh()
  } catch (error) {
    if (notifyFailure(error, failureKey)) await refresh()
  } finally {
    busy.value = null
  }
}

function sendReminder(checkId: number) {
  return run('remind', () => safetyApi.sendReminder(checkId), 'safetyCheck.results.reminded', 'safetyCheck.results.remind_failed')
}

async function closeSafetyCheck(checkId: number) {
  if (!confirm(t('safetyCheck.results.end_confirm'))) return
  await run('close', () => safetyApi.closeSafetyCheck(checkId), 'safetyCheck.results.ended', 'safetyCheck.results.end_failed')
}

watch(() => [props.checkId, props.canManage], reset, { immediate: true })
</script>

<template>
  <DashboardErrorState
    v-if="loadError"
    :error="loadError"
    testid="safety-check-detail-error"
    @retry="reset"
  />
  <div v-else-if="!detail" class="space-y-4">
    <Skeleton height="4rem" />
    <Skeleton height="8rem" />
  </div>

  <div v-else class="space-y-6" data-testid="safety-check-detail">
    <div class="flex flex-wrap items-start justify-between gap-2">
      <div class="min-w-0">
        <h2 class="break-words text-xl font-bold">
          <span v-if="detail.check.isDrill" class="text-yellow-600">{{ $t('safetyCheck.drill') }}</span>
          {{ detail.check.title }}
        </h2>
        <div class="mt-1 flex flex-wrap items-center gap-2">
          <Tag
            :value="detail.check.status === 'ACTIVE' ? $t('safetyCheck.active') : $t('safetyCheck.closed')"
            :severity="detail.check.status === 'ACTIVE' ? 'danger' : 'secondary'"
            rounded
            data-testid="safety-check-status"
          />
          <span class="text-xs text-surface-500">{{ formatDateTime(detail.check.createdAt) }}</span>
        </div>
      </div>
      <div v-if="canManage && detail.check.status === 'ACTIVE'" class="flex flex-wrap gap-2">
        <Button
          :label="$t('safetyCheck.results.remind')"
          icon="pi pi-bell"
          size="small"
          outlined
          :loading="busy === 'remind'"
          :disabled="busy !== null || detail.unresponded.length === 0"
          data-testid="safety-check-remind"
          @click="sendReminder(detail.check.id)"
        />
        <Button
          :label="$t('safetyCheck.results.end')"
          icon="pi pi-times"
          size="small"
          severity="secondary"
          :loading="busy === 'close'"
          :disabled="busy !== null"
          data-testid="safety-check-close"
          @click="closeSafetyCheck(detail.check.id)"
        />
      </div>
    </div>

    <p v-if="detail.check.message" class="whitespace-pre-wrap break-words text-sm">{{ detail.check.message }}</p>

    <SafetyResponseForm :key="detail.check.id" :check="detail.check" :can-respond="canRespond" @changed="refresh" />

    <SafetyResultsDashboard v-if="detail.results" :results="detail.results" :unresponded="detail.unresponded" />
  </div>
</template>
