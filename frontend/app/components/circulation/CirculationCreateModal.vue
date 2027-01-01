<script setup lang="ts">
import type { MemberResponse } from '~/types/member'
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import { useTeamCrud } from '~/composables/team/useTeamCrud'
import {
  isUnknownOutcome,
  useCirculationAttachmentUpload,
} from '~/composables/circulation/useCirculationAttachmentUpload'
import CirculationAttachmentNotices from './CirculationAttachmentNotices.vue'
import CirculationAttachmentPicker from './CirculationAttachmentPicker.vue'

/**
 * 回覧板 作成モーダル（③ 作成モーダル）。
 *
 * <p>一覧（CirculationList）の `@create` で「回覧作成」ボタンが押されたときに開く。
 * タイトル・本文・あて先（チーム・組織のメンバーから複数選択）・回覧モード・添付を入力し、回覧を
 * 作成（DRAFT）→ 添付を1件ずつ送る → 全件成功なら開始（activate）して「回覧中」で一覧に出す。
 * 途中で失敗したら開始せず、下書きを残したまま再試行・失敗分を外して開始・閉じるを選ばせる
 * （回覧は作り直さない）。別ページ遷移はしない（ダイアログ完結）。</p>
 *
 * <p>BE の実 DTO に合わせて実装している:</p>
 * <ul>
 *   <li>作成: `POST /api/v1/{teams|organizations}/{scopeId}/circulations`（CreateDocumentRequest =
 *     {title, body, circulationMode?, priority?, dueDate?, recipients:[{userId, sortOrder}]}）。
 *     scopeId は数値 ID（slug ではない）のため、送信時に slug → 数値 ID を解決する。</li>
 *   <li>開始: `POST /api/v1/{teams|organizations}/{scopeId}/circulations/{documentId}/activate`</li>
 *   <li>メンバー一覧: `GET /api/v1/{teams|organizations}/{slug}/members`（あて先選択肢）</li>
 * </ul>
 *
 * <p>回覧モードは BE の `CirculationMode` enum（SIMULTANEOUS / SEQUENTIAL / HYBRID）に合わせる。
 * - SIMULTANEOUS: 全員 sortOrder=0（一斉回覧）
 * - SEQUENTIAL: 選択順に sortOrder=0,1,2,…（全員順番に回覧）
 * - HYBRID: 先頭 N 人が sortOrder=0,1,…,N-1（順番）、残り全員が sortOrder=N（一斉）。
 *   sequentialCount=N を送信ボディに含める（BE が 1 ≤ N < あて先数 を検証する）。
 * SEQUENTIAL / HYBRID 時の回覧順は recipients の sortOrder で表現し、並べ替えできる。</p>
 */
const props = defineProps<{
  /** v-model:visible。 */
  visible: boolean
  scopeType: 'team' | 'organization'
  /** チーム・組織の slug（メンバー一覧 EP・数値 ID 解決に使用）。 */
  scopeSlug: string
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  /** 作成 + 開始が完了したとき。親が一覧を再取得できるよう通知する。 */
  created: []
  /** 下書きが残った（残ったかもしれない）とき。親は下書きが見える一覧にする。 */
  draftSaved: []
}>()

const { t } = useI18n()
const { showError, showSuccess, showWarn, showInfo } = useNotification()
const { getMembers: getTeamMembers } = useTeamMembers()
const { getMembers: getOrganizationMembers, getOrganization } = useOrganizationApi()
const { getTeam } = useTeamCrud()
const {
  createScopedCirculation,
  activateCirculation,
  getScopedCirculation,
} = useCirculationApi()
const errorReport = useErrorReport()
const upload = useCirculationAttachmentUpload()
const {
  items: uploadItems,
  rejections: uploadRejections,
  uploading,
  unregistered,
  failureReasons,
} = upload

type CirculationMode = 'SIMULTANEOUS' | 'SEQUENTIAL' | 'HYBRID'
type CirculationPriority = 'NORMAL' | 'URGENT'

// === フォーム状態 ===
const title = ref('')
const body = ref('')
const circulationMode = ref<CirculationMode>('SIMULTANEOUS')
const priority = ref<CirculationPriority>('NORMAL')
const dueDate = ref<string>('')

// === あて先選択状態 ===
const members = ref<MemberResponse[]>([])
const membersLoading = ref(false)
/** 選択済みあて先の userId 配列。SEQUENTIAL 時はこの並び順が回覧順（先頭から sortOrder 0,1,2,…）。 */
const selectedUserIds = ref<number[]>([])

/** HYBRID モード: 先頭 N 人（順番）の人数。1 ≤ N < あて先数。 */
const sequentialCount = ref<number>(1)

const submitting = ref(false)
/** 作成できた回覧（下書き）。これがある間は作り直さない。 */
const draft = ref<{ documentId: number; scopeId: string } | null>(null)
/** 下書きができた後の行き詰まり。 */
const stalled = ref<'upload' | 'activate' | 'changed' | null>(null)
/** 作成の応答が不明（通信断・5xx）。二重にできないよう、開き直すまで作成させない。 */
const createUnknown = ref(false)
/** 失敗した添付を外せなかった。 */
const dropFailed = ref(false)
/** 配布開始の応答待ち（結果の確認を含む）。 */
let activating = false
/** 開閉のたびに進める。前に開いたときの応答を次の表示に混ぜない。 */
let generation = 0
const locked = computed(() => submitting.value || draft.value !== null)

const MAX_TITLE = 200

const modeOptions = computed(() => [
  { value: 'SIMULTANEOUS' as const, label: t('circulation.create.mode.SIMULTANEOUS') },
  { value: 'SEQUENTIAL' as const, label: t('circulation.create.mode.SEQUENTIAL') },
  { value: 'HYBRID' as const, label: t('circulation.create.mode.HYBRID') },
])

const priorityOptions = computed(() => [
  { value: 'NORMAL' as const, label: t('circulation.create.priority.NORMAL') },
  { value: 'URGENT' as const, label: t('circulation.create.priority.URGENT') },
])

/** 選択済みあて先を選択順に並べた MemberResponse 配列（順次回覧の並び順表示用）。 */
const selectedMembers = computed<MemberResponse[]>(() => {
  const byId = new Map(members.value.map(m => [m.userId, m]))
  return selectedUserIds.value
    .map(id => byId.get(id))
    .filter((m): m is MemberResponse => m !== undefined)
})

/** 並び順 UI（moveUp/moveDown）を表示するモードか（SEQUENTIAL または HYBRID）。 */
const showOrder = computed(() =>
  circulationMode.value === 'SEQUENTIAL' || circulationMode.value === 'HYBRID',
)

/** HYBRID モードか。 */
const isHybrid = computed(() => circulationMode.value === 'HYBRID')

/** HYBRID 時の sequentialCount の有効な最大値（あて先数 - 1）。 */
const maxSequentialCount = computed(() => Math.max(selectedUserIds.value.length - 1, 1))

/** HYBRID 時の sequentialCount バリデーションエラー。 */
const sequentialCountError = computed(() => {
  if (!isHybrid.value) return null
  const n = sequentialCount.value
  const recipientCount = selectedUserIds.value.length
  if (recipientCount <= 1) {
    return t('circulation.create.error.hybrid_needs_two_or_more')
  }
  if (n < 1 || n >= recipientCount) {
    return t('circulation.create.error.sequential_count_range', { max: recipientCount - 1 })
  }
  return null
})

// === バリデーション ===
const titleError = computed(() => {
  const trimmed = title.value.trim()
  if (trimmed.length === 0) return t('circulation.create.error.title_required')
  if (trimmed.length > MAX_TITLE) return t('circulation.create.error.title_too_long')
  return null
})
const bodyError = computed(() =>
  body.value.trim().length === 0 ? t('circulation.create.error.body_required') : null,
)
const recipientsError = computed(() =>
  selectedUserIds.value.length === 0 ? t('circulation.create.error.recipients_required') : null,
)
const validationErrors = computed(() =>
  [titleError.value, bodyError.value, recipientsError.value, sequentialCountError.value]
    .filter((message): message is string => message !== null),
)
const shownFailures = computed(() => (stalled.value === 'upload' ? failureReasons.value : []))
const hasNotices = computed(
  () =>
    createUnknown.value
    || stalled.value !== null
    || uploadRejections.value.length > 0
    || validationErrors.value.length > 0,
)
const canSubmit = computed(
  () =>
    !submitting.value &&
    draft.value === null &&
    !createUnknown.value &&
    titleError.value === null &&
    bodyError.value === null &&
    recipientsError.value === null &&
    sequentialCountError.value === null,
)

function displayMemberLabel(m: MemberResponse): string {
  return m.displayName
}

function toggleMember(userId: number) {
  const idx = selectedUserIds.value.indexOf(userId)
  if (idx >= 0) {
    selectedUserIds.value.splice(idx, 1)
  } else {
    selectedUserIds.value.push(userId)
  }
}

function isSelected(userId: number): boolean {
  return selectedUserIds.value.includes(userId)
}

/** SEQUENTIAL 時の並び替え: 選択済みあて先を 1 つ上へ。 */
function moveUp(index: number) {
  if (index <= 0) return
  const arr = selectedUserIds.value
  const tmp = arr[index]!
  arr[index] = arr[index - 1]!
  arr[index - 1] = tmp
}

/** SEQUENTIAL 時の並び替え: 選択済みあて先を 1 つ下へ。 */
function moveDown(index: number) {
  const arr = selectedUserIds.value
  if (index >= arr.length - 1) return
  const tmp = arr[index]!
  arr[index] = arr[index + 1]!
  arr[index + 1] = tmp
}

async function loadMembers() {
  const started = generation
  membersLoading.value = true
  try {
    const getMembers = props.scopeType === 'team' ? getTeamMembers : getOrganizationMembers
    const res = await getMembers(props.scopeSlug, { size: 200 })
    if (started === generation) members.value = res.data
  } catch {
    if (started !== generation) return
    showError(t('circulation.create.error.members_load_failed'))
    members.value = []
  } finally {
    if (started === generation) membersLoading.value = false
  }
}

/** フォームを初期状態に戻す。 */
function resetForm() {
  title.value = ''
  body.value = ''
  circulationMode.value = 'SIMULTANEOUS'
  priority.value = 'NORMAL'
  dueDate.value = ''
  selectedUserIds.value = []
  sequentialCount.value = 1
  submitting.value = false
  draft.value = null
  stalled.value = null
  createUnknown.value = false
  dropFailed.value = false
  activating = false
  upload.reset()
}

/**
 * 選択あて先から recipients ペイロードを構築する。
 * - SIMULTANEOUS: 全員 sortOrder=0（同時回覧）
 * - SEQUENTIAL: 選択順に sortOrder=0,1,2,…（順次回覧）
 * - HYBRID: 先頭 N 人が sortOrder=0,1,…,N-1（順番）、残り全員が sortOrder=N（一斉）
 */
function buildRecipients(): Array<{ userId: number; sortOrder: number }> {
  if (circulationMode.value === 'SEQUENTIAL') {
    return selectedUserIds.value.map((userId, index) => ({ userId, sortOrder: index }))
  }
  if (circulationMode.value === 'HYBRID') {
    const n = sequentialCount.value
    return selectedUserIds.value.map((userId, index) => ({
      userId,
      sortOrder: index < n ? index : n,
    }))
  }
  return selectedUserIds.value.map(userId => ({ userId, sortOrder: 0 }))
}

function buildRequestBody(): Record<string, unknown> {
  const requestBody: Record<string, unknown> = {
    title: title.value.trim(),
    body: body.value.trim(),
    circulationMode: circulationMode.value,
    priority: priority.value,
    recipients: buildRecipients(),
  }
  if (dueDate.value) {
    requestBody.dueDate = dueDate.value
  }
  // HYBRID 時のみ sequentialCount を送信（BE: 1 ≤ N < あて先数 を検証）。
  if (circulationMode.value === 'HYBRID') {
    requestBody.sequentialCount = sequentialCount.value
  }
  return requestBody
}

/** 配布開始まで済んだ。閉じた後に届いた場合は、通知と一覧の更新だけにする。 */
function complete(started: number) {
  showSuccess(t('circulation.create.success'))
  if (started !== generation) {
    emit('created')
    return
  }
  resetForm()
  emit('created')
  emit('update:visible', false)
}

/** 下書きを残したまま閉じられたことを知らせる。fileCount は添付が終わっていない件数。 */
function notifyDraftLeft(fileCount: number) {
  if (fileCount > 0) showWarn(t('circulation.create.closed.unattached', { count: fileCount }))
  else showInfo(t('circulation.create.closed.draft_saved'))
}

async function activate(started: number) {
  activating = true
  try {
    await activateOrConfirm(started)
  } finally {
    if (started === generation) activating = false
  }
}

async function activateOrConfirm(started: number) {
  const target = draft.value
  if (!target) return
  const scope = props.scopeType
  try {
    await activateCirculation(scope, target.scopeId, target.documentId)
  } catch (error) {
    errorReport.captureQuiet(error, { context: 'circulation-create' })
    // 応答が失われただけで開始できていることがあるので、取り直して確かめる。
    let status: string | null = null
    try {
      status = (await getScopedCirculation(scope, target.scopeId, target.documentId)).data.status
    } catch (detailError) {
      errorReport.captureQuiet(detailError, { context: 'circulation-create' })
    }
    if (status === 'ACTIVE') complete(started)
    else if (started === generation) {
      stalled.value = status === null || status === 'DRAFT' ? 'activate' : 'changed'
    } else {
      // 閉じた後に、開始できていないと分かった。画面の案内は見えないので通知する。
      emit('draftSaved')
      if (status === 'DRAFT') showInfo(t('circulation.create.closed.draft_saved'))
      else if (status === null) showWarn(t('circulation.create.stalled.activate'))
    }
    return
  }
  complete(started)
}

/** 未登録の添付を送り、全件そろったら開始する。 */
async function sendAttachmentsAndActivate(started: number) {
  const target = draft.value
  if (!target) return
  if (unregistered.value.length > 0) {
    const result = await upload.uploadAll(target.documentId)
    if (result.stale || started !== generation) return
    if (result.stateConflict) {
      // ほかの画面で状態が変わった。取り直して表示を合わせる。
      stalled.value = 'changed'
      emit('draftSaved')
      return
    }
    if (unregistered.value.length > 0) {
      stalled.value = 'upload'
      return
    }
  }
  await activate(started)
}

/** 二重送信を防いで、下書き作成後の手順を1つ実行する。 */
async function runStep(step: (started: number) => Promise<void>) {
  if (submitting.value) return
  const started = generation
  submitting.value = true
  stalled.value = null
  dropFailed.value = false
  try {
    await step(started)
  } finally {
    if (started === generation) submitting.value = false
  }
}

async function submit() {
  if (!canSubmit.value) return
  await runStep(async (started) => {
    const scope = props.scopeType
    const slug = props.scopeSlug
    const requestBody = buildRequestBody()
    // 閉じると添付の一覧は消えるので、知らせるための件数を控えておく（送信中は増減できない）。
    const fileCount = unregistered.value.length
    let scopeId: string
    try {
      // 作成 EP のパス変数は数値 ID（slug ではない）。slug から数値 ID を解決する。
      const res = scope === 'team' ? await getTeam(slug) : await getOrganization(slug)
      scopeId = String(res.data.id)
    } catch (error) {
      errorReport.captureQuiet(error, { context: 'circulation-create' })
      // 閉じた後でも、作れなかったことは知らせる。
      showError(t('circulation.create.failed'))
      return
    }
    if (started !== generation) {
      // 作成要求を送る前に閉じた。何も作られていないことを知らせる。
      showError(t('circulation.create.failed'))
      return
    }
    let documentId: number
    try {
      documentId = (await createScopedCirculation(scope, scopeId, requestBody)).data.id
    } catch (error) {
      errorReport.captureQuiet(error, { context: 'circulation-create' })
      // できたかどうか分からないときは、自動で送り直さず一覧を確かめてもらう。
      if (isUnknownOutcome(error)) {
        // 閉じた後は画面の案内が見えないので、通知で知らせる。
        if (started === generation) createUnknown.value = true
        else showError(t('circulation.create.unknown'))
        emit('draftSaved')
      } else {
        showError(t('circulation.create.failed'))
      }
      return
    }
    if (started !== generation) {
      // 閉じた後に下書きができた。一覧で見えるようにする。
      emit('draftSaved')
      notifyDraftLeft(fileCount)
      return
    }
    draft.value = { documentId, scopeId }
    await sendAttachmentsAndActivate(started)
  })
}

function retryUpload() {
  return runStep(sendAttachmentsAndActivate)
}

function retryActivate() {
  return runStep(activate)
}

/** 失敗した添付を外して開始する。登録の結果が不明な分は、決着をつけて消せるまで開始しない。 */
function dropFailedAndActivate() {
  return runStep(async (started) => {
    const target = draft.value
    if (!target) return
    const outcome = await upload.dropUnregistered(target.documentId)
    if (started !== generation) return
    if (outcome === 'changed') {
      stalled.value = 'changed'
      emit('draftSaved')
      return
    }
    if (outcome === 'failed') {
      dropFailed.value = true
      stalled.value = 'upload'
      return
    }
    await activate(started)
  })
}

function close() {
  emit('update:visible', false)
}

// visible が true になったらメンバーを取得してフォームを初期化する。
watch(
  () => props.visible,
  (isVisible) => {
    generation++
    if (isVisible) {
      resetForm()
      loadMembers()
      return
    }
    // 途中で閉じた。できた下書きが一覧で見えるようにする。
    if (draft.value) {
      emit('draftSaved')
      // 配布開始の応答待ちや、状態がほかで変わった場合は、下書きとは言い切れないので知らせない。
      if (!activating && stalled.value !== 'changed') notifyDraftLeft(unregistered.value.length)
    }
    upload.reset()
  },
)

onBeforeUnmount(() => {
  generation++
  upload.reset()
})
</script>

<template>
  <Dialog
    :visible="visible"
    :header="t('circulation.create.title')"
    :modal="true"
    :closable="true"
    :style="{ width: '600px', maxWidth: '95vw' }"
    :draggable="false"
    :pt="{ root: { class: 'circulation-dialog' } }"
    @update:visible="close"
  >
    <div class="flex flex-col gap-5 py-1">
      <!-- 回覧ができた後の入力は反映されないので固定する。 -->
      <fieldset :disabled="locked" class="m-0 flex min-w-0 flex-col gap-5 border-0 p-0" data-testid="circulation-create-fields">
      <!-- タイトル -->
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium" for="circ-create-title">
          {{ t('circulation.create.field.title') }}
          <span class="text-red-500">*</span>
        </label>
        <InputText
          id="circ-create-title"
          v-model="title"
          :maxlength="MAX_TITLE"
          :placeholder="t('circulation.create.field.title_placeholder')"
          class="w-full"
        />
        <p class="text-xs text-surface-400">{{ title.trim().length }} / {{ MAX_TITLE }}</p>
      </div>

      <!-- 本文 -->
      <div class="flex flex-col gap-1">
        <label class="text-sm font-medium" for="circ-create-body">
          {{ t('circulation.create.field.body') }}
          <span class="text-red-500">*</span>
        </label>
        <Textarea
          id="circ-create-body"
          v-model="body"
          rows="5"
          auto-resize
          :placeholder="t('circulation.create.field.body_placeholder')"
          class="w-full text-sm"
        />
      </div>

      <!-- 回覧モード -->
      <div class="flex flex-col gap-1">
        <span class="text-sm font-medium">
          {{ t('circulation.create.field.mode') }}
          <span class="text-red-500">*</span>
        </span>
        <div class="flex flex-wrap gap-2">
          <button
            v-for="opt in modeOptions"
            :key="opt.value"
            type="button"
            class="rounded-lg border px-3 py-1.5 text-sm transition-colors disabled:cursor-not-allowed disabled:opacity-50"
            :class="circulationMode === opt.value
              ? 'border-primary-500 bg-primary-100 text-primary-700'
              : 'border-surface-300 bg-surface-0 enabled:hover:border-primary-300 dark:border-surface-600 dark:bg-surface-800'"
            @click="circulationMode = opt.value"
          >
            {{ opt.label }}
          </button>
        </div>
        <p class="text-xs text-surface-400">
          {{ t(`circulation.create.mode_hint.${circulationMode}`) }}
        </p>
      </div>

      <!-- HYBRID: 順番回覧の人数（先頭 N 人） -->
      <div v-if="isHybrid" class="flex flex-col gap-1">
        <label class="text-sm font-medium" for="circ-create-seq-count">
          {{ t('circulation.create.field.sequential_count') }}
          <span class="text-red-500">*</span>
        </label>
        <template v-if="selectedUserIds.length <= 1">
          <p class="text-xs text-surface-400">
            {{ t('circulation.create.hybrid_seq_count_needs_two') }}
          </p>
        </template>
        <template v-else>
          <InputNumber
            id="circ-create-seq-count"
            v-model="sequentialCount"
            :min="1"
            :max="maxSequentialCount"
            :placeholder="t('circulation.create.field.sequential_count_placeholder')"
            show-buttons
            button-layout="horizontal"
            class="w-36"
          />
          <p class="text-xs text-surface-400">
            {{ t('circulation.create.hybrid_seq_count_hint', { max: maxSequentialCount }) }}
          </p>
        </template>
      </div>

      <!-- あて先選択 -->
      <div class="flex flex-col gap-2">
        <span class="text-sm font-medium">
          {{ t('circulation.create.field.recipients') }}
          <span class="text-red-500">*</span>
          <span class="ml-1 text-xs font-normal text-surface-400">
            {{ t('circulation.create.recipients_selected', { count: selectedUserIds.length }) }}
          </span>
        </span>

        <div v-if="membersLoading" class="flex justify-center py-4">
          <LoadingBounce />
        </div>
        <div v-else-if="members.length === 0" class="text-sm text-surface-400">
          {{ t('circulation.create.no_members') }}
        </div>
        <div
          v-else
          class="max-h-48 overflow-y-auto rounded-lg border border-surface-200 p-1"
        >
          <button
            v-for="m in members"
            :key="m.userId"
            type="button"
            class="flex w-full items-center gap-2 rounded px-2 py-1.5 text-left text-sm transition-colors enabled:hover:bg-surface-50 dark:enabled:hover:bg-surface-800 disabled:cursor-not-allowed disabled:opacity-50"
            @click="toggleMember(m.userId)"
          >
            <Checkbox
              :model-value="isSelected(m.userId)"
              :binary="true"
              :disabled="locked"
              readonly
              @click.stop="toggleMember(m.userId)"
            />
            <span class="truncate">{{ displayMemberLabel(m) }}</span>
          </button>
        </div>

        <!-- SEQUENTIAL / HYBRID: 回覧順（並べ替え可能） -->
        <div v-if="showOrder && selectedMembers.length > 0" class="mt-1">
          <p class="mb-1 text-xs font-medium text-surface-500">
            {{ t('circulation.create.order_title') }}
          </p>
          <ul class="flex flex-col gap-1">
            <template
              v-for="(m, index) in selectedMembers"
              :key="m.userId"
            >
              <!-- HYBRID: 境界線（先頭 N 人 → 残り一斉）を区切り表示 -->
              <li
                v-if="isHybrid && index === sequentialCount"
                class="flex items-center gap-2 py-0.5"
              >
                <div class="h-px flex-1 bg-primary-200" />
                <span class="text-xs text-primary-500">
                  {{ t('circulation.create.hybrid_boundary') }}
                </span>
                <div class="h-px flex-1 bg-primary-200" />
              </li>
              <li
                class="flex items-center gap-2 rounded-lg border px-2 py-1.5 text-sm"
                :class="isHybrid && index >= sequentialCount
                  ? 'border-surface-100 bg-surface-50'
                  : 'border-surface-200'"
              >
                <span
                  class="w-5 text-center text-xs font-semibold"
                  :class="isHybrid && index >= sequentialCount ? 'text-surface-300' : 'text-surface-400'"
                >
                  {{ isHybrid && index >= sequentialCount ? '―' : index + 1 }}
                </span>
                <span class="min-w-0 flex-1 truncate">{{ displayMemberLabel(m) }}</span>
                <Button
                  icon="pi pi-arrow-up"
                  text
                  rounded
                  size="small"
                  :disabled="index === 0"
                  :aria-label="t('circulation.create.move_up')"
                  @click="moveUp(index)"
                />
                <Button
                  icon="pi pi-arrow-down"
                  text
                  rounded
                  size="small"
                  :disabled="index === selectedMembers.length - 1"
                  :aria-label="t('circulation.create.move_down')"
                  @click="moveDown(index)"
                />
              </li>
            </template>
          </ul>
        </div>
      </div>

      <!-- 優先度・締切 -->
      <div class="flex flex-wrap gap-4">
        <div class="flex flex-col gap-1">
          <span class="text-sm font-medium">{{ t('circulation.create.field.priority') }}</span>
          <div class="flex gap-2">
            <button
              v-for="opt in priorityOptions"
              :key="opt.value"
              type="button"
              class="rounded-lg border px-3 py-1.5 text-sm transition-colors disabled:cursor-not-allowed disabled:opacity-50"
              :class="priority === opt.value
                ? 'border-primary-500 bg-primary-100 text-primary-700'
                : 'border-surface-300 bg-surface-0 enabled:hover:border-primary-300 dark:border-surface-600 dark:bg-surface-800'"
              @click="priority = opt.value"
            >
              {{ opt.label }}
            </button>
          </div>
        </div>
        <div class="flex flex-col gap-1">
          <label class="text-sm font-medium" for="circ-create-due">
            {{ t('circulation.create.field.due_date') }}
          </label>
          <InputText
            id="circ-create-due"
            v-model="dueDate"
            type="date"
            class="w-44"
          />
        </div>
      </div>

      </fieldset>

      <!-- 添付 -->
      <div class="flex flex-col gap-2">
        <span class="text-sm font-medium">{{ t('circulation.create.field.attachments') }}</span>
        <CirculationAttachmentPicker
          :items="uploadItems"
          :uploading="uploading"
          :can-add="!locked"
          :can-remove="!locked"
          @add="upload.addFiles($event)"
          @remove="upload.remove($event)"
        />
      </div>
    </div>

    <template #footer>
      <div class="flex w-full min-w-0 flex-col gap-3">
      <!-- 本文をスクロールしていても見えるよう、案内はすべてここに出す。 -->
      <CirculationAttachmentNotices
        v-if="hasNotices"
        :failures="shownFailures"
        :rejections="uploadRejections"
        :alert-key="`${createUnknown}:${stalled ?? ''}:${dropFailed}`"
        :has-alert="createUnknown || stalled !== null"
      >
        <div v-if="createUnknown" role="alert" data-testid="circulation-create-unknown">
          <p>{{ t('circulation.create.unknown') }}</p>
          <p>{{ t('circulation.create.unknown_reopen') }}</p>
        </div>
        <div v-if="stalled" role="alert" class="flex flex-col gap-1" data-testid="circulation-create-stalled">
          <p v-if="stalled === 'upload'">{{ t('circulation.create.stalled.upload', { count: unregistered.length }) }}</p>
          <p v-else-if="stalled === 'activate'">{{ t('circulation.create.stalled.activate') }}</p>
          <p v-else>{{ t('circulation.create.stalled.changed', { count: unregistered.length }) }}</p>
          <p v-if="dropFailed">{{ t('circulation.create.stalled.drop_failed') }}</p>
        </div>
        <!-- 入力の不足（送信ボタンを押せない理由） -->
        <template #after>
          <div v-if="validationErrors.length > 0" class="flex flex-col gap-1 text-xs">
            <p v-for="message in validationErrors" :key="message">{{ message }}</p>
          </div>
        </template>
      </CirculationAttachmentNotices>
      <div class="flex flex-wrap justify-end gap-2">
        <Button
          data-testid="circulation-create-close"
          :label="t(draft ? (stalled === 'changed' ? 'circulation.detail.close' : 'circulation.create.close_as_draft') : 'circulation.create.cancel')"
          text
          @click="close"
        />
        <Button
          v-if="stalled === 'upload'"
          data-testid="circulation-create-drop"
          :label="t('circulation.create.drop_and_start')"
          severity="secondary"
          outlined
          @click="dropFailedAndActivate"
        />
        <Button
          v-if="stalled === 'upload'"
          data-testid="circulation-create-retry-upload"
          :label="t('circulation.create.retry_upload')"
          icon="pi pi-refresh"
          @click="retryUpload"
        />
        <Button
          v-if="stalled === 'activate'"
          data-testid="circulation-create-retry-activate"
          :label="t('circulation.create.retry_activate')"
          icon="pi pi-refresh"
          @click="retryActivate"
        />
        <Button
          v-if="!draft || submitting"
          data-testid="circulation-create-submit"
          :label="t('circulation.create.submit')"
          icon="pi pi-send"
          :loading="submitting"
          :disabled="!canSubmit"
          @click="submit"
        />
      </div>
      </div>
    </template>
  </Dialog>
</template>
