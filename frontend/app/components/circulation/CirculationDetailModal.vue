<script setup lang="ts">
import type {
  CirculationDocumentDetail,
  CirculationRecipient,
  CirculationComment,
  CirculationAttachment,
} from '~/types/circulation'
import type { ElectronicSeal } from '~/types/seal'
import { useTeamMembers } from '~/composables/team/useTeamMembers'
import { isInfrastructureRateLimit } from '~/composables/useApi'
import {
  circulationErrorCode,
  useCirculationAttachmentUpload,
} from '~/composables/circulation/useCirculationAttachmentUpload'
import CirculationAttachmentNotices from './CirculationAttachmentNotices.vue'
import CirculationAttachmentPicker from './CirculationAttachmentPicker.vue'

/**
 * 回覧板 詳細モーダル（③ 詳細モーダル＋押印UI）。
 *
 * <p>一覧（CirculationList）の `@select` でカードが選択されたときに開く。あて先ごとの
 * 押印状況・コメント・添付を表示し、回覧が ACTIVE で自分があて先（PENDING）なら印鑑を選んで押印できる。
 * 別ページ遷移はしない（ダイアログ完結）。</p>
 *
 * <p>BE 応答の実形に合わせて実装している:</p>
 * <ul>
 *   <li>本体: `GET /api/v1/{teams|organizations}/{scopeId}/circulations/{documentId}`（フラットな DocumentResponse・受信者は含まない）</li>
 *   <li>あて先: `GET /api/v1/circulations/{documentId}/recipients`（表示名なし → メンバー一覧で補完）</li>
 *   <li>コメント: `GET/POST /api/v1/circulations/{documentId}/comments`</li>
 *   <li>添付: `GET /api/v1/circulations/{documentId}/attachments`</li>
 *   <li>添付の追加・削除（下書きの作成者・管理者）: `POST .../attachments/upload-url`・`POST .../attachments`・`DELETE .../attachments/{attachmentId}`</li>
 *   <li>添付の保存: `GET /api/v1/circulations/{documentId}/attachments/{attachmentId}/download-url`</li>
 *   <li>押印: `POST /api/v1/circulations/{documentId}/stamp`（StampRequest = {sealId, sealVariant?, tiltAngle?, isFlipped?}）</li>
 * </ul>
 */
const props = defineProps<{
  /** 表示中の回覧文書 ID。 */
  documentId: number | null
  /** スコープの数値 ID（詳細 EP のパス変数）。一覧 item.scopeId 由来。 */
  scopeId: string
  /** スコープの slug（メンバー一覧 EP・表示名解決に使用）。 */
  scopeSlug: string
  /** v-model:visible。 */
  visible: boolean
  scopeType: 'team' | 'organization'
  canManage?: boolean
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  /** 押印や添付の追加・削除で内容が変わったとき。親が一覧を再取得できるよう通知する。 */
  stamped: []
}>()

const { t } = useI18n()
const { showError, showSuccess, showWarn } = useNotification()
const { relativeTime } = useRelativeTime()
const authStore = useAuthStore()
const {
  getScopedCirculation,
  getRecipients,
  getComments,
  createComment,
  getAttachments,
  getCirculationAttachmentDownloadUrl,
  stampDocument,
  skipStamp,
  adminSkipRecipient,
  deleteAttachment,
} = useCirculationApi()
const upload = useCirculationAttachmentUpload()
const {
  items: uploadItems,
  rejections: uploadRejections,
  uploading,
  unregistered,
  failureReasons,
} = upload
const { getSeals } = useSealApi()
const { getMembers: getTeamMembers } = useTeamMembers()
const { getMembers: getOrganizationMembers } = useOrganizationApi()

const currentUserId = computed(() => authStore.currentUser?.id ?? null)

const loading = ref(false)
/**
 * 読めない回覧（あて先でない一般メンバー・他人の下書き・他テナント・退団者など）は、BE が不在と同一の
 * 404 を返す（CMP-261126-2258 / CMP-261206-0222。閲覧不可を 403 で返すことはない）。
 * 「読み込みに失敗しました」ではなく、見つからない／閲覧できない旨を友好的に表示するためのフラグ。
 */
const notFound = ref(false)

const document = ref<CirculationDocumentDetail | null>(null)
const recipients = ref<CirculationRecipient[]>([])
const comments = ref<CirculationComment[]>([])
const attachments = ref<CirculationAttachment[]>([])
/** 添付一覧の取得に失敗した（添付 0 件とは区別する）。 */
const attachmentsLoadFailed = ref(false)
const attachmentsRetrying = ref(false)
/** 保存用 URL を取得中の添付 ID（添付ごとに二重呼び出しを防ぐ）。 */
const downloadingIds = ref(new Set<number>())
/** 削除の確認中の添付 ID。 */
const deleteTarget = ref<number | null>(null)
const deleting = ref(false)
/** 添付の追加・削除から一覧の取り直しが終わるまで。古い一覧を基に次の操作をさせない。 */
const attachmentsBusy = ref(false)
/** 添付の追加・削除が通らなかった理由（表示を合わせた後も残す）。 */
const attachmentNotice = ref<'changed' | 'delete_failed' | 'drop_failed' | null>(null)
/** userId → displayName の解決マップ（スコープのメンバー一覧 EP で構築）。 */
const displayNames = ref<Record<number, string>>({})

// === 押印 UI 状態 ===
const seals = ref<ElectronicSeal[]>([])
const selectedSealId = ref<number | null>(null)
/** 印鑑一覧の取得に失敗した（印鑑 0 件とは区別する。押印は不可、スキップは可。A4-5 T9）。 */
const sealLoadFailed = ref(false)
const stampComment = ref('')
const stampPanelOpen = ref(false)
const stamping = ref(false)
const skipTarget = ref<number | null>(null)
const skipReason = ref('')
const skipping = ref(false)
let displayGeneration = 0
/** 添付一覧の取得ごとに進める。最新の要求の結果だけを反映する。 */
let attachmentsGeneration = 0
const validSkipReason = computed(() => skipReason.value.trim().length > 0 && skipReason.value.trim().length <= 255)

function openSkip(userId: number) {
  skipTarget.value = userId
  skipReason.value = ''
}

async function submitSkip() {
  const target = skipTarget.value
  if (skipping.value || props.documentId === null || target === null || document.value?.status !== 'ACTIVE') return
  const recipient = recipients.value.find(r => r.userId === target && r.status === 'PENDING')
  if (!recipient || (target !== currentUserId.value && (!props.canManage || !validSkipReason.value))) return
  const docId = props.documentId
  const generation = displayGeneration
  const scopeType = props.scopeType
  const scopeId = props.scopeId
  skipping.value = true
  try {
    if (target === currentUserId.value) await skipStamp(docId)
    else await adminSkipRecipient(docId, target, skipReason.value.trim())
  } catch {
    showError(t('circulation.detail.skip.failed'))
    skipping.value = false
    return
  }
  showSuccess(t('circulation.detail.skip.success'))
  emit('stamped')
  if (generation === displayGeneration && props.visible) {
    skipTarget.value = null
    await reloadAfterStamp(() => generation === displayGeneration && props.visible, docId, scopeType, scopeId)
  }
  skipping.value = false
}

// === 添付 ===
const attachmentsSection = ref<HTMLElement | null>(null)

/**
 * 操作に使ったボタンが消えてフォーカスが行き場を失ったら、近い操作へ戻す。
 * 利用者がほかの要素へ移したフォーカスは奪わない。
 */
async function restoreFocus(...testIds: string[]) {
  const generation = displayGeneration
  await nextTick()
  // この画面の `document` は回覧の ref なので、ブラウザの方は window から取る。
  const active = window.document.activeElement
  if (generation !== displayGeneration || (active !== null && active !== window.document.body)) return
  for (const testId of [...testIds, 'attachments-retry', 'circulation-attachment-pick', 'attachments-heading']) {
    const target = attachmentsSection.value?.querySelector<HTMLElement>(`[data-testid="${testId}"]`)
    if (target) {
      target.focus()
      return
    }
  }
}

/** 添付の追加・削除・取り外しを終える。 */
async function finishAttachments(generation: number) {
  if (generation !== displayGeneration) return
  attachmentsBusy.value = false
  await restoreFocus()
}

async function cancelDelete(attachmentId: number) {
  deleteTarget.value = null
  await restoreFocus(`attachment-delete-${attachmentId}`)
}

/** 添付一覧を取得する。表示が切り替わった後や、後から始めた取得がある場合の応答は反映しない。 */
async function loadAttachments(docId: number) {
  const generation = ++attachmentsGeneration
  try {
    const res = await getAttachments(docId)
    if (generation !== attachmentsGeneration) return
    attachments.value = res.data
    attachmentsLoadFailed.value = false
    // どの経路で取り直しても、登録済みのものを再試行の対象に残さない。
    upload.forgetRegistered(res.data.map(a => a.fileKey))
  } catch {
    if (generation !== attachmentsGeneration) return
    attachments.value = []
    attachmentsLoadFailed.value = true
  }
}

async function retryAttachments() {
  if (props.documentId === null || attachmentsRetrying.value) return
  uploadRejections.value = []
  const generation = displayGeneration
  attachmentsRetrying.value = true
  await loadAttachments(props.documentId)
  if (generation !== displayGeneration) return
  attachmentsRetrying.value = false
  await restoreFocus()
}

function attachmentName(attachment: CirculationAttachment): string {
  return attachment.originalFilename?.trim() || t('circulation.detail.attachment.unnamed')
}

/**
 * 同じタブで保存を始める。保存名と `attachment` 指定は署名付き URL 側が持つ。
 * URL を残さないため、要素は DOM に追加せず使い捨てる。
 */
function startDownload(url: string) {
  // この画面の `document` は回覧の ref なので、ブラウザの方は window から取る。
  const anchor = window.document.createElement('a')
  anchor.href = url
  anchor.click()
}

async function downloadAttachment(attachmentId: number) {
  const docId = props.documentId
  if (docId === null || downloadingIds.value.has(attachmentId)) return
  const generation = displayGeneration
  downloadingIds.value.add(attachmentId)
  try {
    const res = await getCirculationAttachmentDownloadUrl(docId, attachmentId)
    // モーダルを閉じた・別の回覧に切り替えた後の応答では保存を始めない。
    if (generation === displayGeneration) startDownload(res.data.downloadUrl)
  } catch (err) {
    // 5xx（CMP-261125-1951）と基盤のレート制限 429 のトーストは useApi が一元的に出す。ここでは重ねない。
    const error = err as { statusCode?: number, response?: { status?: number }, data?: unknown }
    const status = error.statusCode ?? error.response?.status
    const notified = status !== undefined
      && (status >= 500 || (status === 429 && isInfrastructureRateLimit(error.data)))
    if (generation === displayGeneration && !notified) {
      showError(t('circulation.detail.attachment.download_failed'))
    }
  } finally {
    if (generation === displayGeneration) downloadingIds.value.delete(attachmentId)
  }
}

/** 添付の追加・削除は、下書きの作成者本人かスコープの管理者だけ（BE と同じ）。 */
const canEditAttachments = computed(
  () => document.value?.status === 'DRAFT'
    && (props.canManage === true || (currentUserId.value !== null && document.value.createdBy === currentUserId.value)),
)

const hasNotices = computed(
  () =>
    document.value !== null
    && !loading.value
    && !notFound.value
    && (attachmentNotice.value !== null || uploadRejections.value.length > 0 || failureReasons.value.length > 0),
)

/** ほかの画面で状態が変わった。本体と添付を取り直して表示を合わせる。 */
async function reloadAfterConflict(docId: number) {
  const generation = displayGeneration
  attachmentNotice.value = 'changed'
  emit('stamped')
  try {
    const detail = await getScopedCirculation(props.scopeType, props.scopeId, docId)
    if (generation !== displayGeneration) return
    document.value = detail.data
  } catch (err) {
    if (generation !== displayGeneration) return
    if (isNotFoundError(err)) notFound.value = true
    else showError(t('circulation.detail.load_failed'))
    return
  }
  await loadAttachments(docId)
}

/** 選んだ（または再試行する）添付を送り、一覧を合わせる。 */
async function sendAttachments() {
  const docId = props.documentId
  if (docId === null || attachmentsBusy.value || !canEditAttachments.value || unregistered.value.length === 0) return
  const generation = displayGeneration
  attachmentsBusy.value = true
  attachmentNotice.value = null
  try {
    await uploadAndReload(docId, generation)
  } finally {
    await finishAttachments(generation)
  }
}

async function uploadAndReload(docId: number, generation: number) {
  const result = await upload.uploadAll(docId)
  if (result.stale || generation !== displayGeneration) {
    // 途中で閉じた。それまでに登録できた分があるので、一覧の件数を取り直してもらう。
    emit('stamped')
    return
  }
  if (result.stateConflict) {
    upload.reset()
    await reloadAfterConflict(docId)
    return
  }
  // 配布開始の確認に出る件数が古くならないようにする。
  if (uploadItems.value.some(i => i.status === 'registered')) emit('stamped')
  await loadAttachments(docId)
}

function addAttachments(files: File[]) {
  // 一覧を取れていない間は、件数や同名を確かめられないので足さない。
  if (attachmentsBusy.value || attachmentsLoadFailed.value || !canEditAttachments.value) return
  upload.addFiles(files, attachments.value.map(a => ({ name: a.originalFilename ?? '', size: a.fileSize ?? 0 })))
  sendAttachments()
}

/** 別の操作を始めたら、前に選べなかったファイルの案内は消す。 */
function clearRejections() {
  uploadRejections.value = []
}

function retrySend() {
  clearRejections()
  sendAttachments()
}

function startDelete(attachmentId: number) {
  clearRejections()
  deleteTarget.value = attachmentId
}

/** 選んだファイルを外す。登録の結果が不明な分は、決着をつけて消せるまで外さない。 */
async function removeUpload(key: number) {
  const docId = props.documentId
  const item = uploadItems.value.find(i => i.key === key)
  if (docId === null || !item || attachmentsBusy.value || !canEditAttachments.value) return
  clearRejections()
  if (!item.registrationUnknown) {
    upload.remove(key)
    return
  }
  const generation = displayGeneration
  attachmentsBusy.value = true
  attachmentNotice.value = null
  try {
    const outcome = await upload.drop(docId, item)
    if (generation !== displayGeneration) return
    if (outcome === 'changed') {
      upload.reset()
      await reloadAfterConflict(docId)
      return
    }
    if (outcome === 'failed') attachmentNotice.value = 'drop_failed'
    await loadAttachments(docId)
  } finally {
    await finishAttachments(generation)
  }
}

async function confirmDelete(attachmentId: number) {
  const docId = props.documentId
  if (docId === null || attachmentsBusy.value || !canEditAttachments.value) return
  const generation = displayGeneration
  attachmentsBusy.value = true
  deleting.value = true
  attachmentNotice.value = null
  clearRejections()
  try {
    await deleteAttachment(docId, attachmentId)
    // 応答待ちに閉じていても、一覧の件数は合わせる。
    emit('stamped')
    if (generation !== displayGeneration) return
    showSuccess(t('circulation.attachment.delete.success'))
    await loadAttachments(docId)
  } catch (err) {
    if (generation !== displayGeneration) return
    const code = circulationErrorCode(err)
    // 回覧そのものが無くなっていた場合も、追加のときと同じく取り直して「見つからない」を出す。
    if (code === 'CIRCULATION_001') {
      upload.reset()
      await reloadAfterConflict(docId)
    }
    else if (code === 'CIRCULATION_005' || code === 'CIRCULATION_020') await reloadAfterConflict(docId)
    // すでに消えていた。一覧を合わせるだけでよい。
    else if (code === 'CIRCULATION_003') await loadAttachments(docId)
    else attachmentNotice.value = 'delete_failed'
  } finally {
    if (generation === displayGeneration) {
      deleting.value = false
      deleteTarget.value = null
    }
    await finishAttachments(generation)
  }
}

// === コメント投稿状態 ===
const commentBody = ref('')
const postingComment = ref(false)

/** 404（不在・読めない回覧と同一応答）かどうかを判定する型ガード。 */
function isNotFoundError(err: unknown): boolean {
  const status = (err as { response?: { status?: number }, statusCode?: number })
  return status?.response?.status === 404 || status?.statusCode === 404
}

/**
 * 現在のユーザーが「PENDING のあて先」かつ回覧が ACTIVE かどうか（押印・スキップの表示条件）。
 * BE は押印・スキップを ACTIVE のみ許可する（INVALID_DOCUMENT_STATUS）ため、取消・完了・下書きでは出さない。
 */
const myPendingRecipient = computed<CirculationRecipient | null>(() => {
  if (currentUserId.value === null || document.value?.status !== 'ACTIVE') return null
  return recipients.value.find(
    r => r.userId === currentUserId.value && r.status === 'PENDING',
  ) ?? null
})

/** コメント入力の表示条件（BE の createComment は DRAFT / ACTIVE のみ許可）。 */
const canComment = computed(() => document.value?.status === 'DRAFT' || document.value?.status === 'ACTIVE')

const stampedCount = computed(
  () => recipients.value.filter(r => r.status === 'STAMPED').length,
)
const totalRecipientCount = computed(() => recipients.value.length)

function displayNameFor(userId: number): string {
  return displayNames.value[userId] ?? t('circulation.detail.unknown_user')
}

function statusClass(status: string): string {
  switch (status) {
    case 'DRAFT': return 'bg-surface-100 text-surface-600'
    case 'ACTIVE': return 'bg-blue-100 text-blue-700'
    case 'COMPLETED': return 'bg-green-100 text-green-700'
    case 'CANCELLED': return 'bg-red-100 text-red-600'
    default: return 'bg-surface-100 text-surface-600'
  }
}

function statusLabel(status: string): string {
  return t(`circulation.status.${status}`)
}

function recipientStatusClass(status: string): string {
  switch (status) {
    case 'STAMPED': return 'bg-green-100 text-green-700'
    case 'SKIPPED': return 'bg-surface-200 text-surface-600'
    case 'REJECTED': return 'bg-red-100 text-red-600'
    default: return 'bg-amber-100 text-amber-700'
  }
}

function recipientStatusLabel(status: string): string {
  return t(`circulation.recipient_status.${status}`)
}

/** 表示名マップをメンバー一覧から構築する（ベストエフォート・失敗しても致命的でない）。 */
async function loadDisplayNames(isCurrent: () => boolean) {
  try {
    const getMembers = props.scopeType === 'team' ? getTeamMembers : getOrganizationMembers
    const res = await getMembers(props.scopeSlug, { size: 200 })
    const map: Record<number, string> = {}
    for (const m of res.data) {
      map[m.userId] = m.displayName
    }
    if (isCurrent()) displayNames.value = map
  } catch {
    // 表示名解決は補助情報。失敗時は「不明なユーザー」で代替する。
    if (isCurrent()) displayNames.value = {}
  }
}

/**
 * 自分の印鑑一覧を取得し、1 つだけなら自動選択する。
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 印鑑の一覧は範囲内（マスター裁可 2026-12-17 Q1）なので閉鎖中も取る。
 * 失敗は印鑑 0 件と区別して表示する（押印は不可、スキップは可）。
 */
async function loadSeals(isCurrent: () => boolean) {
  if (currentUserId.value === null) return
  sealLoadFailed.value = false
  try {
    const list = await getSeals(currentUserId.value)
    if (!isCurrent()) return
    seals.value = list
    if (list.length === 1) {
      selectedSealId.value = list[0]!.sealId
    }
  } catch {
    if (!isCurrent()) return
    seals.value = []
    sealLoadFailed.value = true
  }
}

async function loadAll() {
  if (props.documentId === null) return
  // この読み込みの世代。表示が切り替わった後に届いた結果は、loading の解除も含めて何も反映しない。
  const generation = displayGeneration
  const isCurrent = () => generation === displayGeneration
  loading.value = true
  notFound.value = false
  document.value = null
  recipients.value = []
  comments.value = []
  attachments.value = []
  attachmentsLoadFailed.value = false
  stampPanelOpen.value = false
  stampComment.value = ''
  skipTarget.value = null
  skipReason.value = ''
  selectedSealId.value = null
  const docId = props.documentId
  try {
    // 本体取得。読めない回覧は不在と同一の 404（一覧に出る回覧と同じ定義）。
    const detail = await getScopedCirculation(props.scopeType, props.scopeId, docId)
    if (!isCurrent()) return
    document.value = detail.data
  } catch (err) {
    if (!isCurrent()) return
    if (isNotFoundError(err)) {
      notFound.value = true
      loading.value = false
      return
    }
    showError(t('circulation.detail.load_failed'))
    loading.value = false
    return
  }

  // 以降は本体取得に成功した（＝閲覧権あり）あとの付随情報。個別失敗は握りつぶさず
  // ベストエフォートで空表示にとどめる（本体が見えていれば致命的でない）。
  await Promise.all([
    loadDisplayNames(isCurrent),
    loadSeals(isCurrent),
    (async () => {
      try {
        const res = await getRecipients(docId)
        if (isCurrent()) recipients.value = res.data
      } catch {
        if (isCurrent()) recipients.value = []
      }
    })(),
    (async () => {
      try {
        const res = await getComments(docId)
        if (isCurrent()) comments.value = res.data
      } catch {
        if (isCurrent()) comments.value = []
      }
    })(),
    loadAttachments(docId),
  ])
  if (isCurrent()) loading.value = false
}

async function submitStamp() {
  if (props.documentId === null) return
  if (selectedSealId.value === null) {
    showError(t('circulation.detail.stamp.select_seal'))
    return
  }
  stamping.value = true
  // 押印の応答待ちにモーダルが別の回覧へ切り替わっても取り違えないよう、対象とコメントを押印開始時に確定する。
  const docId = props.documentId
  const commentAtStart = stampComment.value.trim()
  const generation = displayGeneration
  const scopeType = props.scopeType
  const scopeId = props.scopeId
  const isCurrent = () => generation === displayGeneration && props.visible
  try {
    // 押印に使う印鑑は選択した自分の印鑑。バリアントは BE が印鑑の DB の値で決める（送る値は参考）。
    const seal = seals.value.find(s => s.sealId === selectedSealId.value)
    try {
      await stampDocument(docId, {
        sealId: selectedSealId.value,
        sealVariant: seal?.variant,
        tiltAngle: 0,
        isFlipped: false,
      })
    } catch {
      showError(t('circulation.detail.stamp.failed'))
      return
    }
    // ここから先は押印済み。後続の失敗で押印の失敗を出したり再押印したりしない（AC-3j）。
    showSuccess(t('circulation.detail.stamp.success'))
    // 押印任意コメントが入力されていればコメントとして添える。失敗は押印の成功を覆さず、コメントの失敗として知らせる。
    if (commentAtStart.length > 0) {
      try {
        await createComment(docId, commentAtStart)
      } catch {
        showError(t('circulation.detail.stamp.comment_failed'))
      }
    }
    // 画面のクリアと再取得は、押印した回覧をまだ表示しているときだけ（submitSkip と同じ世代確認）。
    if (isCurrent()) {
      stampPanelOpen.value = false
      stampComment.value = ''
      // 状況を再取得して STAMPED 反映・進捗更新する。
      await reloadAfterStamp(isCurrent, docId, scopeType, scopeId)
    }
    emit('stamped')
  } finally {
    stamping.value = false
  }
}

/** 押印後に本体・あて先・コメントを取り直して STAMPED/COMPLETED を反映する。 */
async function reloadAfterStamp(
  isCurrent = () => true,
  docId = props.documentId,
  scopeType = props.scopeType,
  scopeId = props.scopeId,
) {
  if (docId === null) return
  try {
    const detail = await getScopedCirculation(scopeType, scopeId, docId)
    if (isCurrent()) document.value = detail.data
  } catch {
    // 本体再取得失敗は無視（直前まで見えていた本体を保持）。
  }
  try {
    const res = await getRecipients(docId)
    if (isCurrent()) recipients.value = res.data
  } catch {
    // あて先再取得失敗は無視。
  }
  try {
    const res = await getComments(docId)
    if (isCurrent()) comments.value = res.data
  } catch {
    // コメント再取得失敗は無視。
  }
}

async function submitComment() {
  if (props.documentId === null) return
  const body = commentBody.value.trim()
  if (body.length === 0) return
  postingComment.value = true
  try {
    await createComment(props.documentId, body)
    commentBody.value = ''
    const res = await getComments(props.documentId)
    comments.value = res.data
  } catch {
    showError(t('circulation.detail.comment.failed'))
  } finally {
    postingComment.value = false
  }
}

function close() {
  emit('update:visible', false)
}

// visible が true になり documentId が確定したら取得を開始する。
watch(
  () => [props.visible, props.documentId, props.scopeType, props.scopeId, props.scopeSlug] as const,
  ([isVisible, docId], previous) => {
    // 添付が終わらないまま閉じた（切り替えた）ら、黙って中止せずに知らせる。
    if (previous?.[0] && unregistered.value.length > 0) {
      showWarn(t('circulation.attachment.closed_unattached', { count: unregistered.value.length }))
    }
    displayGeneration++
    attachmentsGeneration++
    // 取得中の表示状態は前の表示のもの。持ち越さない。
    downloadingIds.value.clear()
    attachmentsRetrying.value = false
    upload.reset()
    deleteTarget.value = null
    deleting.value = false
    attachmentsBusy.value = false
    attachmentNotice.value = null
    if (isVisible && docId !== null) {
      loadAll()
    }
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  displayGeneration++
  attachmentsGeneration++
  upload.reset()
})
</script>

<template>
  <Dialog
    :visible="visible"
    :header="t('circulation.detail.title')"
    :modal="true"
    :closable="true"
    :style="{ width: '640px', maxWidth: '95vw' }"
    :draggable="false"
    :pt="{ root: { class: 'circulation-dialog' }, footer: { class: hasNotices ? '' : '!hidden' } }"
    @update:visible="close"
  >
    <!-- 404: 不在・読めない回覧（BE は同一応答）。 -->
    <div v-if="notFound" class="py-10 text-center" data-testid="circulation-detail-not-found">
      <i class="pi pi-lock mb-3 text-4xl text-surface-300" />
      <p class="text-surface-500">{{ t('circulation.detail.not_found') }}</p>
      <Button
        :label="t('circulation.detail.close')"
        text
        class="mt-4"
        @click="close"
      />
    </div>

    <div v-else-if="loading" class="flex justify-center py-12">
      <LoadingBounce />
    </div>

    <div v-else-if="document" class="flex flex-col gap-5 py-1">
      <!-- ヘッダー: ステータス・タイトル・締切・進捗 -->
      <div>
        <div class="mb-1 flex items-center gap-2">
          <span
            :class="statusClass(document.status)"
            class="rounded px-2 py-0.5 text-xs font-medium"
          >
            {{ statusLabel(document.status) }}
          </span>
          <h2 class="text-base font-semibold">{{ document.title }}</h2>
        </div>
        <div class="flex flex-wrap items-center gap-3 text-xs text-surface-400">
          <span v-if="document.createdByName">
            {{ t('circulation.detail.created_by', { name: document.createdByName }) }}
          </span>
          <span>{{ relativeTime(document.createdAt) }}</span>
          <span v-if="document.dueDate">
            <i class="pi pi-clock" /> {{ t('circulation.detail.due', { date: document.dueDate }) }}
          </span>
        </div>
      </div>

      <!-- 進捗 -->
      <div class="flex items-center gap-2 text-sm">
        <i class="pi pi-check-circle text-green-600" />
        <span class="font-medium">{{ stampedCount }} / {{ totalRecipientCount }}</span>
        <span class="text-surface-400">{{ t('circulation.detail.progress') }}</span>
      </div>

      <!-- 本文 -->
      <div v-if="document.body" class="whitespace-pre-wrap rounded-lg bg-surface-50 p-3 text-sm">
        {{ document.body }}
      </div>

      <!-- 押印パネル（回覧が ACTIVE で、自分が PENDING のあて先のときのみ） -->
      <div
        v-if="myPendingRecipient"
        class="rounded-lg border border-primary-200 bg-primary-50 p-3"
      >
        <Button
          data-testid="skip-self"
          :label="t('circulation.detail.skip.button')"
          :disabled="skipping"
          text
          @click="openSkip(myPendingRecipient.userId)"
        />
        <Button
          v-if="!stampPanelOpen"
          data-testid="stamp-open"
          :label="t('circulation.detail.stamp.open')"
          icon="pi pi-pencil"
          @click="stampPanelOpen = true"
        />
        <div v-else class="flex flex-col gap-3">
          <p class="text-sm font-medium">{{ t('circulation.detail.stamp.choose_seal') }}</p>

          <div v-if="sealLoadFailed" data-testid="stamp-seal-load-error" class="text-sm text-red-600">
            {{ t('circulation.detail.stamp.seal_load_failed') }}
          </div>
          <div v-else-if="seals.length === 0" data-testid="stamp-no-seal" class="text-sm text-surface-500">
            <p>{{ t('circulation.detail.stamp.no_seal') }}</p>
            <GuardedLink to="/settings/seals" class="mt-1 inline-flex items-center text-xs text-primary hover:underline">
              <i class="pi pi-arrow-right mr-1" />
              {{ t('circulation.detail.stamp.go_to_seal_settings') }}
            </GuardedLink>
          </div>
          <div v-else class="grid gap-2 sm:grid-cols-3">
            <button
              v-for="seal in seals"
              :key="seal.sealId"
              :data-testid="`stamp-seal-${seal.sealId}`"
              type="button"
              class="flex flex-col items-center rounded-lg border p-2 transition-colors"
              :class="selectedSealId === seal.sealId
                ? 'border-primary-500 bg-primary-100'
                : 'border-surface-300 bg-surface-0 hover:border-primary-300'"
              @click="selectedSealId = seal.sealId"
            >
              <!-- eslint-disable-next-line vue/no-v-html -->
              <div class="mb-1 flex h-16 w-16 items-center justify-center" v-html="sanitizeHtml(seal.svgData, { allowSvg: true })" />
              <span class="text-xs">{{ seal.displayText }}</span>
            </button>
          </div>

          <Textarea
            v-model="stampComment"
            :placeholder="t('circulation.detail.stamp.comment_placeholder')"
            rows="2"
            auto-resize
            class="w-full text-sm"
          />

          <div class="flex justify-end gap-2">
            <Button
              :label="t('circulation.detail.cancel')"
              text
              :disabled="stamping"
              @click="stampPanelOpen = false"
            />
            <Button
              data-testid="stamp-submit"
              :label="t('circulation.detail.stamp.submit')"
              icon="pi pi-check"
              :loading="stamping"
              :disabled="selectedSealId === null || seals.length === 0 || sealLoadFailed"
              @click="submitStamp"
            />
          </div>
        </div>
      </div>

      <!-- あて先リスト -->
      <div>
        <h3 class="mb-2 text-sm font-semibold">{{ t('circulation.detail.recipients') }}</h3>
        <div v-if="recipients.length === 0" class="text-sm text-surface-400">
          {{ t('circulation.detail.no_recipients') }}
        </div>
        <ul v-else class="flex flex-col gap-1">
          <li
            v-for="r in recipients"
            :key="r.id"
            class="flex items-center justify-between rounded-lg border border-surface-200 px-3 py-2 text-sm"
          >
            <span class="truncate">{{ displayNameFor(r.userId) }}</span>
            <span class="flex items-center gap-2">
              <span
                :class="recipientStatusClass(r.status)"
                class="rounded px-2 py-0.5 text-xs font-medium"
              >
                {{ recipientStatusLabel(r.status) }}
              </span>
              <Button
                v-if="canManage && document.status === 'ACTIVE' && r.status === 'PENDING' && r.userId !== currentUserId"
                :data-testid="`skip-recipient-${r.userId}`"
                :label="t('circulation.detail.skip.button')"
                :disabled="skipping"
                text
                @click="openSkip(r.userId)"
              />
              <span v-if="r.stampedAt" class="text-xs text-surface-400">
                {{ relativeTime(r.stampedAt) }}
              </span>
            </span>
          </li>
        </ul>
      </div>

      <div v-if="skipTarget !== null" class="rounded-lg border border-surface-300 p-3">
        <p>{{ skipTarget === currentUserId ? t('circulation.detail.skip.confirm_self') : t('circulation.detail.skip.confirm_admin', { name: displayNameFor(skipTarget) }) }}</p>
        <Textarea v-if="skipTarget !== currentUserId" v-model="skipReason" data-testid="skip-reason" :placeholder="t('circulation.detail.skip.reason')" rows="2" class="w-full" />
        <div class="flex justify-end gap-2">
          <Button :label="t('circulation.detail.cancel')" :disabled="skipping" text @click="skipTarget = null" />
          <Button data-testid="skip-confirm" :label="t('circulation.detail.skip.confirm')" :loading="skipping" :disabled="skipping || (skipTarget !== currentUserId && !validSkipReason)" @click="submitSkip" />
        </div>
      </div>

      <!-- 添付 -->
      <div v-if="attachments.length > 0 || attachmentsLoadFailed || canEditAttachments || attachmentNotice" ref="attachmentsSection">
        <h3 tabindex="-1" data-testid="attachments-heading" class="mb-2 text-sm font-semibold">{{ t('circulation.detail.attachments') }}</h3>
        <div v-if="attachmentsLoadFailed" data-testid="attachments-load-error" role="alert" class="flex flex-wrap items-center gap-2 text-sm text-red-600">
          <span>{{ t('circulation.detail.attachment.list_failed') }}</span>
          <Button
            data-testid="attachments-retry"
            :label="t('circulation.detail.attachment.retry')"
            :loading="attachmentsRetrying"
            text
            class="min-h-11"
            @click="retryAttachments"
          />
        </div>
        <ul v-else class="flex flex-col gap-1">
          <li v-for="a in attachments" :key="a.id" class="flex flex-col gap-1">
            <div class="flex items-center gap-2">
            <!-- 処理中も disabled にしない（キーボードのフォーカスを失わせない）。二重呼び出しは関数側で止める。 -->
            <button
              type="button"
              :data-testid="`attachment-download-${a.id}`"
              :aria-label="t(downloadingIds.has(a.id) ? 'circulation.detail.attachment.preparing_label' : 'circulation.detail.attachment.download_label', { name: attachmentName(a) })"
              :aria-busy="downloadingIds.has(a.id)"
              :aria-disabled="downloadingIds.has(a.id)"
              class="flex min-h-11 w-full min-w-0 items-center gap-2 rounded-lg border border-surface-200 px-3 py-2 text-left text-sm hover:border-primary-300 focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary aria-disabled:cursor-wait"
              @click="downloadAttachment(a.id)"
            >
              <i class="pi pi-paperclip shrink-0 text-surface-400" aria-hidden="true" />
              <span class="min-w-0 flex-1 break-all">{{ attachmentName(a) }}</span>
              <span v-if="downloadingIds.has(a.id)" class="flex shrink-0 items-center gap-1 text-xs text-surface-500">
                <i class="pi pi-spin pi-spinner" aria-hidden="true" />
                {{ t('circulation.detail.attachment.preparing') }}
              </span>
              <i v-else class="pi pi-download shrink-0 text-surface-400" aria-hidden="true" />
            </button>
            <button
              v-if="canEditAttachments"
              type="button"
              :data-testid="`attachment-delete-${a.id}`"
              :aria-label="t('circulation.attachment.delete.label', { name: attachmentName(a) })"
              class="min-h-11 min-w-11 shrink-0 rounded-lg border border-surface-200 focus-visible:outline focus-visible:outline-2 focus-visible:outline-primary disabled:opacity-50"
              :disabled="attachmentsBusy"
              @click="startDelete(a.id)"
            >
              <i class="pi pi-trash" aria-hidden="true" />
            </button>
            </div>
            <div v-if="canEditAttachments && deleteTarget === a.id" class="rounded-lg border border-surface-300 p-3 text-sm" data-testid="attachment-delete-confirm">
              <p class="break-all">{{ t('circulation.attachment.delete.confirm', { name: attachmentName(a) }) }}</p>
              <div class="flex justify-end gap-2">
                <Button :label="t('circulation.detail.cancel')" text data-testid="attachment-delete-cancel" :disabled="deleting" @click="cancelDelete(a.id)" />
                <Button data-testid="attachment-delete-accept" :label="t('circulation.attachment.delete.accept')" severity="danger" :loading="deleting" :disabled="attachmentsBusy" @click="confirmDelete(a.id)" />
              </div>
            </div>
          </li>
        </ul>
        <!-- 一覧を取れていない間は足させないが、送っている・失敗したファイルの状況は残す。 -->
        <div v-if="canEditAttachments && (!attachmentsLoadFailed || uploadItems.length > 0)" class="mt-2 flex flex-col gap-2">
          <CirculationAttachmentPicker
            :items="uploadItems"
            :uploading="uploading"
            :can-add="!attachmentsBusy && !attachmentsLoadFailed"
            :can-remove="!attachmentsBusy"
            @add="addAttachments"
            @remove="removeUpload"
          />
          <Button
            v-if="!attachmentsBusy && unregistered.length > 0"
            data-testid="attachment-upload-retry"
            :label="t('circulation.attachment.retry')"
            icon="pi pi-refresh"
            class="min-h-11 self-start"
            outlined
            @click="retrySend"
          />
        </div>
      </div>

      <!-- コメント -->
      <div>
        <h3 class="mb-2 text-sm font-semibold">{{ t('circulation.detail.comments') }}</h3>
        <div v-if="comments.length === 0" class="mb-2 text-sm text-surface-400">
          {{ t('circulation.detail.no_comments') }}
        </div>
        <ul v-else class="mb-3 flex flex-col gap-2">
          <li
            v-for="c in comments"
            :key="c.id"
            class="rounded-lg bg-surface-50 px-3 py-2 text-sm"
          >
            <div class="mb-0.5 flex items-center gap-2 text-xs text-surface-400">
              <span class="font-medium text-surface-600">{{ displayNameFor(c.userId) }}</span>
              <span>{{ relativeTime(c.createdAt) }}</span>
            </div>
            <p class="whitespace-pre-wrap">{{ c.body }}</p>
          </li>
        </ul>
        <!-- コメント作成は DRAFT / ACTIVE のみ（BE: CirculationCommentService.createComment。取消・完了は 409） -->
        <div v-if="canComment" class="flex flex-col gap-2">
          <Textarea
            v-model="commentBody"
            data-testid="comment-input"
            :placeholder="t('circulation.detail.comment.placeholder')"
            rows="2"
            auto-resize
            class="w-full text-sm"
          />
          <div class="flex justify-end">
            <Button
              :label="t('circulation.detail.comment.submit')"
              icon="pi pi-send"
              size="small"
              :loading="postingComment"
              :disabled="commentBody.trim().length === 0"
              @click="submitComment"
            />
          </div>
        </div>
      </div>
    </div>

    <!--
      本文をスクロールしていても見えるよう、添付の案内はスクロール領域の外に出す。
      footer 自体を出し入れすると、Dialog のフォーカストラップが閉じるボタンへフォーカスを移すので、中身だけを切り替える。
    -->
    <template #footer>
      <CirculationAttachmentNotices
        v-if="hasNotices"
        :failures="failureReasons"
        :rejections="uploadRejections"
        :alert-key="attachmentNotice ?? ''"
        :has-alert="attachmentNotice !== null"
      >
        <p v-if="attachmentNotice" role="alert" data-testid="attachment-notice">
          {{ t(`circulation.attachment.notice.${attachmentNotice}`) }}
        </p>
      </CirculationAttachmentNotices>
    </template>
  </Dialog>
</template>
