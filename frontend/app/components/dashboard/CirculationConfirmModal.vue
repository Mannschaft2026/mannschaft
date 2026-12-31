<script setup lang="ts">
import CirculationAttachmentDownloadButton from '~/components/circulation/CirculationAttachmentDownloadButton.vue'
import { isNotifiedByUseApi } from '~/composables/useCirculationAttachmentDownload'
import type {
  CirculationAttachment,
  CirculationDocumentDetail,
  CirculationRecipient,
} from '~/types/circulation'
import type { CirculationActionItem, ScopeTabType } from '~/types/dashboard-scope'
import type { ElectronicSeal } from '~/types/seal'
import { parseApiError } from '~/utils/apiError'

/**
 * 要対応ウィジェット — 回覧板確認モーダル。
 *
 * 回覧板アイテムをクリックしたときにページ遷移せず、このモーダルで本文と添付を読んで押印できる
 * （CMP-261228-2324）。
 * - 本体を取り、成功してから添付一覧とあて先を並行で取る。印鑑の一覧は独立して取る
 * - 本体・添付・あて先が揃い、回覧が ACTIVE で本人が PENDING のときだけ押印・スキップを出す
 * - 404（不在と閲覧不可は同一応答）は「見つからない」だけを出し、前の内容を残さない
 * - 印鑑あり → 「確認しました」ボタンで先頭の印鑑で押印・モーダル閉じ（印鑑の選択 UI は持たない。選ぶのは詳細モーダル）
 * - 印鑑なし → 設定ページ（/settings/seals）へのリンクを表示
 * - 印鑑一覧の取得失敗 → 印鑑なしと区別して失敗を表示し、押印は不可・スキップは可
 *
 * 先行リリース A4-5 T9（CMP-261201-2347）: 印鑑の一覧・再生成は範囲内（マスター裁可 2026-12-17 Q1）なので、
 * 閉鎖中も同じに動く。押印できるのは自分の印鑑だけ（BE が受信者本人の印鑑かを照合する）。
 *
 * 設計書: docs/features/F22.1_swipe_scope_dashboard/04_widgets.md §5
 */
const props = defineProps<{
  visible: boolean
  item: CirculationActionItem
  scopeType: ScopeTabType
  scopeId: string
}>()

const emit = defineEmits<{
  'update:visible': [value: boolean]
  confirmed: []
}>()

const { t } = useI18n()
const { showError, showSuccess } = useNotification()
const authStore = useAuthStore()
const { getSeals } = useSealApi()
const { getScopedCirculation, getAttachments, getRecipients, skipStamp, stampDocument }
  = useCirculationApi()
const attachmentDownload = useCirculationAttachmentDownload()
const { formatDate } = useDatetime()

const userId = computed(() => authStore.currentUser?.id ?? null)
const seals = ref<ElectronicSeal[]>([])
const loadingSeals = ref(false)
/** 印鑑一覧の取得に失敗した（印鑑 0 件とは区別する）。 */
const sealLoadFailed = ref(false)
const stamping = ref(false)
const confirmingSkip = ref(false)
const skipping = ref(false)

// === 本文・添付・あて先 ===
// 表示中の回覧の内容。null は「まだ取れていない」。
const detail = ref<CirculationDocumentDetail | null>(null)
const attachments = ref<CirculationAttachment[] | null>(null)
const recipients = ref<CirculationRecipient[] | null>(null)
const detailLoading = ref(false)
const attachmentsLoading = ref(false)
const recipientsLoading = ref(false)
const detailFailed = ref(false)
const attachmentsFailed = ref(false)
const recipientsFailed = ref(false)
const notFound = ref(false)
/** 順番待ちで押印を拒否された（押印だけ不可。スキップはできる）。 */
const waitingTurn = ref(false)
/** 表示する回覧が変わるたびに進める。古い世代の応答は反映しない。 */
let generation = 0
const contentRoot = ref<HTMLElement | null>(null)
const footerRoot = ref<HTMLElement | null>(null)
const skipMessageId = useId()

// 回覧日と締切は本体の値（要対応の集計 API の circulatedAt / deadline と同じ作成日時と dueDate）を出す。
// 本体を読むまでは入口から受け取った値を使う（入口によっては空）。
const circulatedAt = computed(() => (detail.value ? detail.value.createdAt : props.item.circulatedAt))
const deadline = computed(() => (detail.value ? detail.value.dueDate : props.item.deadline))

/** 印鑑が1つ以上あるか */
const hasSeal = computed(() => seals.value.length > 0)

/** デフォルトで使用する印鑑（最初の1件） */
const defaultSeal = computed(() => seals.value[0] ?? null)

const contentLoading = computed(
  () => detailLoading.value || attachmentsLoading.value || recipientsLoading.value,
)

/** 本人のあて先。未対応の行があればそれを優先する。 */
const myRecipient = computed(() => {
  const mine = (recipients.value ?? []).filter(r => r.userId === userId.value)
  return mine.find(r => r.status === 'PENDING') ?? mine[0] ?? null
})

/** 押印・スキップを出せる（本体・添付・あて先が揃い、ACTIVE で本人が PENDING）。 */
const canAct = computed(
  () => !notFound.value
    && detail.value?.status === 'ACTIVE'
    && attachments.value !== null
    && myRecipient.value?.status === 'PENDING',
)

const busy = computed(() => contentLoading.value || stamping.value || skipping.value)
/** 押印・スキップの送信中は閉じさせない。 */
const submitting = computed(() => stamping.value || skipping.value)

const stateMessage = computed(() => {
  if (notFound.value) return null
  if (detail.value && detail.value.status !== 'ACTIVE') {
    return t('swipeWidgets.actionRequired.circulationModal.notActive', {
      status: t(`circulation.status.${detail.value.status}`),
    })
  }
  if (myRecipient.value && myRecipient.value.status !== 'PENDING') {
    return t('swipeWidgets.actionRequired.circulationModal.alreadyHandled', {
      status: t(`circulation.recipient_status.${myRecipient.value.status}`),
    })
  }
  return waitingTurn.value ? t('swipeWidgets.actionRequired.circulationModal.waitingTurn') : null
})

function close() {
  if (submitting.value) return
  emit('update:visible', false)
}

function onDialogVisibleChange(value: boolean) {
  if (!value && submitting.value) return
  emit('update:visible', value)
}

async function loadSeals() {
  if (userId.value === null) return
  const current = generation
  loadingSeals.value = true
  try {
    const res = await getSeals(userId.value)
    if (current !== generation) return
    seals.value = res
  } catch {
    if (current === generation) sealLoadFailed.value = true
  } finally {
    if (current === generation) loadingSeals.value = false
  }
}

/** 読めない回覧。前に表示した内容と、取得中の添付の保存を捨てる。 */
function markNotFound() {
  notFound.value = true
  detail.value = null
  attachments.value = null
  recipients.value = null
  detailFailed.value = false
  attachmentsFailed.value = false
  recipientsFailed.value = false
  detailLoading.value = false
  attachmentsLoading.value = false
  recipientsLoading.value = false
  confirmingSkip.value = false
  attachmentDownload.invalidate()
}

async function loadAttachments(documentId: number, current: number) {
  attachmentsLoading.value = true
  try {
    const res = await getAttachments(documentId)
    if (current !== generation || notFound.value) return
    attachments.value = res.data
    attachmentsFailed.value = false
  } catch (err) {
    if (current !== generation || notFound.value) return
    attachments.value = null
    if (parseApiError(err).status === 404) markNotFound()
    else attachmentsFailed.value = true
  } finally {
    if (current === generation) attachmentsLoading.value = false
  }
}

async function loadRecipients(documentId: number, current: number) {
  recipientsLoading.value = true
  try {
    const res = await getRecipients(documentId)
    if (current !== generation || notFound.value) return
    recipients.value = res.data
    recipientsFailed.value = false
  } catch (err) {
    if (current !== generation || notFound.value) return
    recipients.value = null
    if (parseApiError(err).status === 404) markNotFound()
    else recipientsFailed.value = true
  } finally {
    if (current === generation) recipientsLoading.value = false
  }
}

/** 本体を取り、読めたら添付一覧とあて先を並行で取る。 */
async function loadContent() {
  // 404 は終端。取り直さない。
  if (notFound.value) return
  const current = generation
  const documentId = Number(props.item.id)
  detailLoading.value = true
  try {
    const res = await getScopedCirculation(
      props.scopeType === 'TEAM' ? 'team' : 'organization',
      props.scopeId,
      documentId,
    )
    if (current !== generation) return
    detail.value = res.data
    detailFailed.value = false
  } catch (err) {
    if (current !== generation) return
    detail.value = null
    attachments.value = null
    recipients.value = null
    if (parseApiError(err).status === 404) markNotFound()
    else detailFailed.value = true
    return
  } finally {
    if (current === generation) detailLoading.value = false
  }
  await Promise.all([loadAttachments(documentId, current), loadRecipients(documentId, current)])
}

/**
 * 操作に使ったボタンが消えてフォーカスが行き場を失ったら、モーダルの中へ戻す。
 * 利用者がほかの要素へ移したフォーカスは奪わない。
 */
async function restoreFocus(current: number) {
  await nextTick()
  const active = document.activeElement
  if (current !== generation || (active && active !== document.body && active.isConnected)) return
  const retryButton = contentRoot.value?.querySelector<HTMLElement>(
    '[data-testid="circulation-confirm-retry"]',
  )
  const target = retryButton ?? contentRoot.value
  target?.focus()
}

/** 失敗した取得だけをやり直す。取得中のものは重ねない。 */
async function retry() {
  if (notFound.value) return
  const current = generation
  const documentId = Number(props.item.id)
  if (detailFailed.value) {
    if (detailLoading.value) return
    await loadContent()
  } else {
    await Promise.all([
      attachmentsFailed.value && !attachmentsLoading.value
        ? loadAttachments(documentId, current)
        : undefined,
      recipientsFailed.value && !recipientsLoading.value
        ? loadRecipients(documentId, current)
        : undefined,
    ])
  }
  await restoreFocus(current)
}

/** 押印・スキップが通らなかった。件数は減らさず、取り直して表示と操作可否を合わせる。 */
async function reloadAfterFailure(current: number) {
  if (current !== generation) return
  await loadContent()
  await restoreFocus(current)
}

async function onConfirm() {
  const seal = defaultSeal.value
  if (!seal || loadingSeals.value || !canAct.value || busy.value || waitingTurn.value) return
  // 送る対象と世代は開始時に固定する。
  const documentId = Number(props.item.id)
  const current = generation
  stamping.value = true
  let failed = false
  let outOfTurn = false
  try {
    await stampDocument(documentId, { sealId: seal.sealId, sealVariant: seal.variant })
    showSuccess(t('swipeWidgets.actionRequired.circulationModal.stampSuccess'))
    if (current === generation) {
      emit('confirmed')
      emit('update:visible', false)
    }
  } catch (err) {
    failed = true
    // 順番待ちは画面内の案内で知らせる（トーストと重ねない）。
    outOfTurn = parseApiError(err).code === 'CIRCULATION_008'
    if (outOfTurn) {
      if (current === generation) waitingTurn.value = true
    } else if (!isNotifiedByUseApi(err)) {
      showError(t('swipeWidgets.actionRequired.circulationModal.stampError'))
    }
  } finally {
    stamping.value = false
  }
  if (!failed) return
  await reloadAfterFailure(current)
  if (!outOfTurn) return
  // 画面内の案内を出せないときだけ、トーストで知らせる。
  if (current !== generation) showError(t('swipeWidgets.actionRequired.circulationModal.waitingTurn'))
  else if (notFound.value) showError(t('swipeWidgets.actionRequired.circulationModal.stampError'))
}

/** 入れ替わった footer のボタンへフォーカスを移す。 */
async function focusFooterButton(testId: string) {
  await nextTick()
  footerRoot.value?.querySelector<HTMLElement>(`[data-testid="${testId}"]`)?.focus()
}

async function openSkipConfirmation() {
  if (!canAct.value || busy.value) return
  confirmingSkip.value = true
  await focusFooterButton('circulation-skip-cancel')
}

async function cancelSkipConfirmation() {
  if (skipping.value) return
  confirmingSkip.value = false
  await focusFooterButton('circulation-skip-self')
}

async function onSkipConfirm() {
  if (!confirmingSkip.value || !canAct.value || busy.value) return
  const documentId = Number(props.item.id)
  const current = generation
  skipping.value = true
  let failed = false
  try {
    await skipStamp(documentId)
    showSuccess(t('circulation.detail.skip.success'))
    if (current === generation) {
      emit('confirmed')
      emit('update:visible', false)
    }
  } catch (err) {
    failed = true
    if (current === generation) confirmingSkip.value = false
    if (!isNotifiedByUseApi(err)) showError(t('circulation.detail.skip.failed'))
  } finally {
    skipping.value = false
  }
  if (failed) await reloadAfterFailure(current)
}

/** 取得中の応答と、添付の保存を捨てる。 */
function discardPending() {
  generation++
  attachmentDownload.invalidate()
}

/** 前に表示した内容を消す。 */
function resetContent() {
  confirmingSkip.value = false
  seals.value = []
  loadingSeals.value = false
  sealLoadFailed.value = false
  detail.value = null
  attachments.value = null
  recipients.value = null
  detailLoading.value = false
  attachmentsLoading.value = false
  recipientsLoading.value = false
  detailFailed.value = false
  attachmentsFailed.value = false
  recipientsFailed.value = false
  notFound.value = false
  waitingTurn.value = false
}

// immediate: true が必須。利用側（ScopeActionRequiredWidget / WidgetCommandCenter）は
// v-if="item" と visible=true を同時にセットするため、初回マウント時に visible の
// false→true 遷移が発生せず、immediate なしでは watch が不発になり印鑑ロードが走らない
// （印鑑登録済みでも「印鑑が設定されていません」誤表示・実機E2Eで捕捉）。
// visible=false でマウントされた場合は if (visible) ガードによりロードしない。再表示または
// 別アイテムへの切替時には、前の文書の内容とスキップ確認を残さない。
watch(
  [() => props.visible, () => props.item.id, () => props.scopeType, () => props.scopeId],
  ([visible]) => {
    discardPending()
    // 閉じる間は中身を消さない（閉じる動きの途中で空にしない）。次に開くときに消す。
    if (visible) {
      resetContent()
      loadSeals()
      loadContent()
    }
  },
  { immediate: true },
)

onBeforeUnmount(discardPending)
</script>

<template>
  <Dialog
    :visible="visible"
    :header="$t('swipeWidgets.actionRequired.circulationModal.title')"
    modal
    :style="{ width: '640px', maxWidth: '95vw' }"
    :pt="{ footer: { class: 'flex-wrap' } }"
    :closable="!submitting"
    :close-on-escape="!submitting"
    @update:visible="onDialogVisibleChange"
  >
    <div ref="contentRoot" tabindex="-1" class="min-w-0 space-y-3">
      <div>
        <p class="text-sm font-semibold text-surface-900 [overflow-wrap:anywhere] dark:text-surface-0">
          {{ item.title }}
        </p>
      </div>

      <div v-if="!notFound" class="flex flex-wrap gap-x-3 gap-y-1 text-xs text-surface-500 dark:text-surface-400">
        <span v-if="circulatedAt">
          <i class="pi pi-calendar mr-1" />
          {{ $t('swipeWidgets.actionRequired.circulationModal.circulatedAt') }}:
          {{ formatDate(circulatedAt) }}
        </span>
        <span v-if="deadline">
          <i class="pi pi-clock mr-1" />
          {{ $t('swipeWidgets.actionRequired.circulationModal.deadline') }}:
          {{ formatDate(deadline) }}
        </span>
        <span
          v-if="attachments && attachments.length > 0"
          data-testid="circulation-confirm-attachment-count"
          class="font-medium"
        >
          <i class="pi pi-paperclip mr-1" aria-hidden="true" />
          {{ $t('swipeWidgets.actionRequired.circulationModal.attachmentCount', { count: attachments.length }) }}
        </span>
      </div>

      <p
        v-if="notFound"
        data-testid="circulation-confirm-not-found"
        role="alert"
        class="py-6 text-center text-sm text-surface-600 dark:text-surface-300"
      >
        {{ $t('circulation.detail.not_found') }}
      </p>

      <p
        v-if="stateMessage"
        data-testid="circulation-confirm-state"
        role="status"
        class="rounded border border-amber-200 bg-amber-50 p-3 text-sm text-amber-700 dark:border-amber-800 dark:bg-amber-900/20 dark:text-amber-300"
      >
        {{ stateMessage }}
      </p>

      <div
        v-if="detailFailed"
        role="alert"
        class="flex flex-wrap items-center gap-2 text-sm text-red-600 dark:text-red-300"
      >
        <span data-testid="circulation-confirm-error">{{ $t('circulation.detail.load_failed') }}</span>
        <Button
          data-testid="circulation-confirm-retry"
          :label="$t('circulation.detail.attachment.retry')"
          :loading="detailLoading"
          text
          class="min-h-11"
          @click="retry"
        />
      </div>

      <div
        v-if="detail?.body"
        data-testid="circulation-confirm-body"
        class="whitespace-pre-wrap rounded-lg bg-surface-50 p-3 text-sm text-surface-900 [overflow-wrap:anywhere] dark:bg-surface-800 dark:text-surface-0"
      >
        {{ detail.body }}
      </div>

      <div v-if="attachments && attachments.length > 0" data-testid="circulation-confirm-attachments">
        <h3 class="mb-2 text-sm font-semibold">{{ $t('circulation.detail.attachments') }}</h3>
        <ul class="flex flex-col gap-1">
          <li v-for="a in attachments" :key="a.id">
            <CirculationAttachmentDownloadButton
              :data-testid="`circulation-confirm-attachment-${a.id}`"
              :attachment="a"
              :loading="attachmentDownload.isDownloading(a.id)"
              @download="attachmentDownload.download(Number(item.id), a)"
            />
          </li>
        </ul>
      </div>

      <div
        v-if="!notFound && (attachmentsFailed || recipientsFailed)"
        role="alert"
        class="flex flex-wrap items-center gap-2 text-sm text-red-600 dark:text-red-300"
      >
        <span v-if="attachmentsFailed" data-testid="circulation-confirm-attachments-error">
          {{ $t('circulation.detail.attachment.list_failed') }}
        </span>
        <span v-if="recipientsFailed" data-testid="circulation-confirm-recipients-error">
          {{ $t('swipeWidgets.actionRequired.circulationModal.recipientsLoadError') }}
        </span>
        <Button
          data-testid="circulation-confirm-retry"
          :label="$t('circulation.detail.attachment.retry')"
          :loading="attachmentsLoading || recipientsLoading"
          text
          class="min-h-11"
          @click="retry"
        />
      </div>

      <div
        v-if="contentLoading"
        data-testid="circulation-confirm-loading"
        role="status"
        class="flex justify-center py-2"
      >
        <LoadingBounce />
        <span class="sr-only">{{ $t('swipeWidgets.actionRequired.circulationModal.loading') }}</span>
      </div>

      <template v-if="canAct">
        <div v-if="loadingSeals" class="py-2 text-center">
          <i class="pi pi-spin pi-spinner text-surface-400" />
        </div>

        <div
          v-else-if="sealLoadFailed"
          data-testid="circulation-seal-load-error"
          class="rounded border border-red-200 bg-red-50 p-3 text-sm dark:bg-red-900/20"
        >
          <p class="text-red-700 dark:text-red-300">
            {{ $t('swipeWidgets.actionRequired.circulationModal.sealLoadError') }}
          </p>
        </div>

        <div
          v-else-if="!hasSeal"
          data-testid="circulation-no-seal"
          class="rounded border border-amber-200 bg-amber-50 p-3 text-sm dark:bg-amber-900/20"
        >
          <p class="text-amber-700 dark:text-amber-300">
            {{ $t('swipeWidgets.actionRequired.circulationModal.noSealMessage') }}
          </p>
          <GuardedLink
            to="/settings/seals"
            class="mt-2 inline-flex items-center text-xs text-primary hover:underline"
            @click="close"
          >
            <i class="pi pi-arrow-right mr-1" />
            {{ $t('swipeWidgets.actionRequired.circulationModal.goToSealSettings') }}
          </GuardedLink>
        </div>
      </template>
    </div>

    <template #footer>
      <div ref="footerRoot" class="flex w-full flex-wrap justify-end gap-2">
        <template v-if="confirmingSkip && canAct">
          <!-- 本文が長くても隠れないよう、確認文はスクロールしない footer に出す。 -->
          <p :id="skipMessageId" data-testid="circulation-skip-message" class="w-full text-left text-sm">
            {{ $t('circulation.detail.skip.confirm_self') }}
          </p>
          <Button
            data-testid="circulation-skip-cancel"
            :aria-describedby="skipMessageId"
            :label="$t('circulation.detail.cancel')"
            severity="secondary"
            :disabled="skipping"
            @click="cancelSkipConfirmation"
          />
          <Button
            data-testid="circulation-skip-confirm"
            :aria-describedby="skipMessageId"
            :label="$t('circulation.detail.skip.confirm')"
            :loading="skipping"
            :disabled="busy"
            @click="onSkipConfirm"
          />
        </template>
        <template v-else>
          <Button
            :label="$t('button.cancel')"
            severity="secondary"
            :disabled="submitting"
            @click="close"
          />
          <Button
            v-if="canAct"
            data-testid="circulation-skip-self"
            :label="$t('circulation.detail.skip.button')"
            severity="secondary"
            :disabled="busy"
            @click="openSkipConfirmation"
          />
          <Button
            v-if="canAct && hasSeal"
            data-testid="circulation-confirm-submit"
            :label="$t('swipeWidgets.actionRequired.circulationModal.confirm')"
            :loading="stamping"
            :disabled="busy || waitingTurn || loadingSeals"
            icon="pi pi-verified"
            @click="onConfirm"
          />
        </template>
      </div>
    </template>
  </Dialog>
</template>
