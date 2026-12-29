<script setup lang="ts">
import type { RespondSafetyCheckRequest, SafetyCheck, SafetyCheckResults, SafetyUnrespondedUser } from '~/types/safety'

/** 選択中の安否確認 1 件。管理者には集計と操作、対象者には回答欄を出す。 */
const props = defineProps<{
  checkId: number
  scopeType: 'TEAM' | 'ORGANIZATION'
  /** 数値の内部 ID。別のスコープの安否確認をこの画面に出さないための照合に使う。 */
  scopeId: number
  /** チーム・組織の正式名。取れていなければ出さない。 */
  scopeName: string | null
  /** スコープの ADMIN / DEPUTY_ADMIN か。偽なら結果 API（403）を呼ばない。 */
  canManage: boolean
  /**
   * 回答・リマインド・終了のあとに一覧を取り直す処理。送信中に選択が外れてこの部品が消えると emit は親へ届かないので、
   * イベントではなく関数で受け取る。
   */
  reloadList: () => unknown
  /** 一覧の取得の失敗（成功なら null）。同じ原因の失敗を一覧と詳細で二重に通知しないために待つ。 */
  listFailure: () => Promise<unknown>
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

type Action = 'respond' | 'remind' | 'close'
/** 送信中の操作（安否確認の ID ごと）。別の行へ移ってもその行の操作を妨げず、戻れば送信中のまま見える。 */
const running = reactive(new Map<number, Action>())
const busy = computed(() => running.get(props.checkId) ?? null)

/** 最後の要求だけを反映する。選択を切り替えたあとに届いた古い応答は捨てる。 */
let requestSeq = 0

/**
 * 詳細を先に取り、成功してから結果と未回答者を取る。見られない ID ではどの API も 404 になるので、
 * 詳細の失敗だけで案内でき、結果と未回答者は呼ばずに済む。
 */
async function fetchDetail(checkId: number): Promise<Detail> {
  const { data: check } = await safetyApi.getSafetyCheck(checkId)
  if (!props.canManage) return { check, results: null, unresponded: [] }
  const [results, unresponded] = await Promise.all([
    safetyApi.getSafetyCheckResults(checkId),
    safetyApi.getUnresponded(checkId),
  ])
  return { check, results: results.data, unresponded: unresponded.data }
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
    const alreadyNotified = isSameSafetyLoadFailure(await props.listFailure(), error)
    // 待つ間に選択が替わっていたら、もう見ていない詳細の失敗は知らせない
    if (seq !== requestSeq) return
    notifyFailure(error, props.canManage ? 'safetyCheck.results.load_failed' : 'safetyCheck.load_failed', alreadyNotified)
  }
}

function reset() {
  detail.value = null
  loadError.value = null
  return load()
}

async function run(checkId: number, action: Action, send: () => Promise<unknown>, successKey: string, failureKey: string) {
  if (running.has(checkId)) return
  const { reloadList } = props
  running.set(checkId, action)
  try {
    let stale = true
    try {
      await send()
      notification.success(t(successKey))
    } catch (error) {
      stale = notifyFailure(error, failureKey)
    }
    if (!stale) return
    // 一覧は送信元の行のために必ず取り直す。詳細は、まだ送信元を表示しているときだけ取り直す
    void reloadList()
    if (!unmounted && props.checkId === checkId) await load()
  } finally {
    running.delete(checkId)
  }
}

function respond(checkId: number, body: RespondSafetyCheckRequest) {
  return run(checkId, 'respond', () => safetyApi.respondToSafetyCheck(checkId, body), 'safetyCheck.respond.submitted', 'safetyCheck.respond.failed')
}

function sendReminder(checkId: number) {
  return run(checkId, 'remind', () => safetyApi.sendReminder(checkId), 'safetyCheck.results.reminded', 'safetyCheck.results.remind_failed')
}

async function closeSafetyCheck(checkId: number) {
  if (!confirm(t('safetyCheck.results.end_confirm'))) return
  await run(checkId, 'close', () => safetyApi.closeSafetyCheck(checkId), 'safetyCheck.results.ended', 'safetyCheck.results.end_failed')
}

let unmounted = false
onBeforeUnmount(() => {
  unmounted = true
  requestSeq++
})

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
    <!-- 1 列表示では詳細まで画面が送られ見出しが隠れるため、ここにも出す -->
    <p
      v-if="scopeName"
      class="!mb-1 min-w-0 text-sm text-surface-500 [overflow-wrap:anywhere]"
      data-testid="safety-detail-scope-name"
    >
      {{ $t(`safetyCheck.scope_type.${scopeType}`) }} {{ scopeName }}
    </p>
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

    <SafetyResponseForm
      :key="detail.check.id"
      :check="detail.check"
      :submitting="busy === 'respond'"
      :disabled="busy !== null"
      @submit="respond(detail.check.id, $event)"
    />

    <SafetyResultsDashboard v-if="detail.results" :results="detail.results" :unresponded="detail.unresponded" />
  </div>
</template>
