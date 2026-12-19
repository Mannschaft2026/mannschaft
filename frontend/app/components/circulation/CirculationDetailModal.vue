<script setup lang="ts">
import type {
  CirculationDocumentDetail,
  CirculationRecipient,
  CirculationComment,
  CirculationAttachment,
} from '~/types/circulation'
import type { ElectronicSeal } from '~/types/seal'
import { useTeamMembers } from '~/composables/team/useTeamMembers'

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
  /** 押印などでステータスが変わったとき。親が一覧を再取得できるよう通知する。 */
  stamped: []
}>()

const { t } = useI18n()
const { showError, showSuccess } = useNotification()
const { relativeTime } = useRelativeTime()
const authStore = useAuthStore()
const {
  getScopedCirculation,
  getRecipients,
  getComments,
  createComment,
  getAttachments,
  stampDocument,
  skipStamp,
  adminSkipRecipient,
} = useCirculationApi()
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
async function loadDisplayNames() {
  try {
    const getMembers = props.scopeType === 'team' ? getTeamMembers : getOrganizationMembers
    const res = await getMembers(props.scopeSlug, { size: 200 })
    const map: Record<number, string> = {}
    for (const m of res.data) {
      map[m.userId] = m.displayName
    }
    displayNames.value = map
  } catch {
    // 表示名解決は補助情報。失敗時は「不明なユーザー」で代替する。
    displayNames.value = {}
  }
}

/**
 * 自分の印鑑一覧を取得し、1 つだけなら自動選択する。
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 印鑑の一覧は範囲内（マスター裁可 2026-12-17 Q1）なので閉鎖中も取る。
 * 失敗は印鑑 0 件と区別して表示する（押印は不可、スキップは可）。
 */
async function loadSeals() {
  if (currentUserId.value === null) return
  sealLoadFailed.value = false
  try {
    const list = await getSeals(currentUserId.value)
    seals.value = list
    if (list.length === 1) {
      selectedSealId.value = list[0]!.sealId
    }
  } catch {
    seals.value = []
    sealLoadFailed.value = true
  }
}

async function loadAll() {
  if (props.documentId === null) return
  loading.value = true
  notFound.value = false
  document.value = null
  recipients.value = []
  comments.value = []
  attachments.value = []
  stampPanelOpen.value = false
  stampComment.value = ''
  skipTarget.value = null
  skipReason.value = ''
  selectedSealId.value = null
  const docId = props.documentId
  try {
    // 本体取得。読めない回覧は不在と同一の 404（一覧に出る回覧と同じ定義）。
    const detail = await getScopedCirculation(props.scopeType, props.scopeId, docId)
    document.value = detail.data
  } catch (err) {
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
    loadDisplayNames(),
    loadSeals(),
    (async () => {
      try {
        const res = await getRecipients(docId)
        recipients.value = res.data
      } catch {
        recipients.value = []
      }
    })(),
    (async () => {
      try {
        const res = await getComments(docId)
        comments.value = res.data
      } catch {
        comments.value = []
      }
    })(),
    (async () => {
      try {
        const res = await getAttachments(docId)
        attachments.value = res.data
      } catch {
        attachments.value = []
      }
    })(),
  ])
  loading.value = false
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
  ([isVisible, docId]) => {
    displayGeneration++
    if (isVisible && docId !== null) {
      loadAll()
    }
  },
  { immediate: true },
)
</script>

<template>
  <Dialog
    :visible="visible"
    :header="t('circulation.detail.title')"
    :modal="true"
    :closable="true"
    :style="{ width: '640px', maxWidth: '95vw' }"
    :draggable="false"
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
      <div v-if="attachments.length > 0">
        <h3 class="mb-2 text-sm font-semibold">{{ t('circulation.detail.attachments') }}</h3>
        <ul class="flex flex-col gap-1">
          <li
            v-for="a in attachments"
            :key="a.id"
            class="flex items-center gap-2 rounded-lg border border-surface-200 px-3 py-2 text-sm"
          >
            <i class="pi pi-paperclip text-surface-400" />
            <span class="truncate">{{ a.originalFilename ?? a.fileKey }}</span>
          </li>
        </ul>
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
  </Dialog>
</template>
