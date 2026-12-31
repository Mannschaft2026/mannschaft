<script setup lang="ts">
import CirculationConfirmActions from '~/components/dashboard/CirculationConfirmActions.vue'
import CirculationConfirmContent from '~/components/dashboard/CirculationConfirmContent.vue'
import CirculationConfirmSealNotice from '~/components/dashboard/CirculationConfirmSealNotice.vue'
import { isNotifiedByUseApi } from '~/composables/useCirculationAttachmentDownload'
import type { CirculationActionItem, ScopeTabType } from '~/types/dashboard-scope'
import { parseApiError } from '~/utils/apiError'

/**
 * 要対応ウィジェット — 回覧板確認モーダル。
 *
 * 回覧板アイテムをクリックしたときにページ遷移せず、このモーダルで本文と添付を読んで押印できる
 * （CMP-261228-2324）。
 * - 取得（本体 → 添付一覧・あて先、独立して印鑑）の状態は useCirculationConfirmContent が持つ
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
const { skipStamp, stampDocument } = useCirculationApi()

const userId = computed(() => authStore.currentUser?.id ?? null)
const {
  seals, loadingSeals, sealLoadFailed, detail, attachments, recipients,
  detailLoading, attachmentsLoading, recipientsLoading,
  detailFailed, attachmentsFailed, recipientsFailed, notFound, attachmentDownload,
  currentGeneration, isCurrent, loadContent, retry, reload, discard,
} = useCirculationConfirmContent(
  () => ({ documentId: Number(props.item.id), scopeType: props.scopeType, scopeId: props.scopeId }),
  () => userId.value,
)

const stamping = ref(false)
const confirmingSkip = ref(false)
const skipping = ref(false)
/** 順番待ちで押印を拒否された（押印だけ不可。スキップはできる）。 */
const waitingTurn = ref(false)
const contentRoot = ref<HTMLElement | null>(null)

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

/** 押印もスキップもできないと決まった（footer に残る1つは「閉じる」）。 */
const dismissOnly = computed(() => !canAct.value && !busy.value)

const stateMessage = computed(() => {
  if (notFound.value) return null
  const status = detail.value?.status
  const mine = myRecipient.value
  const handled = mine && mine.status !== 'PENDING'
    ? t('swipeWidgets.actionRequired.circulationModal.alreadyHandled', {
        status: t(`circulation.recipient_status.${mine.status}`),
      })
    : null
  // 全員が済むと自動で COMPLETED になるので、完了では本人が済ませたことを先に伝える。
  if (status === 'COMPLETED') {
    if (handled) return handled
    // あて先を取り終えるまで決めない（「完了」を出した後で「対応済み」に変えない）。
    if (recipientsLoading.value) return null
  }
  if (status && status !== 'ACTIVE') {
    return t('swipeWidgets.actionRequired.circulationModal.notActive', {
      status: t(`circulation.status.${status}`),
    })
  }
  if (handled) return handled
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

/**
 * 送信を始めたら、押したボタンからモーダルの中へフォーカスを移す。
 * ボタンは送信中に disabled になる・消えるためフォーカスが body に落ち、そこへ後から出る通知
 * （useApi は catch より前に出す）の×が autofocus で取ってしまう。
 */
function holdFocus() {
  contentRoot.value?.focus({ preventScroll: true })
}

/**
 * 操作に使ったボタンが消えてフォーカスが行き場を失ったら、モーダルの中へ戻す。
 * holdFocus で置いたままなら、出し直した再試行ボタンへ移す。
 * 利用者がほかの要素へ移したフォーカスは奪わない。
 */
async function restoreFocus(current: number) {
  await nextTick()
  const active = document.activeElement
  if (!isCurrent(current)) return
  const userMoved = active && active !== document.body && active !== contentRoot.value
  if (userMoved && active.isConnected) return
  const retryButton = contentRoot.value?.querySelector<HTMLElement>(
    '[data-testid="circulation-confirm-retry"]',
  )
  const target = retryButton ?? contentRoot.value
  target?.focus()
}

/** 再試行。押したボタンが消えたらフォーカスを戻す。 */
async function onRetry() {
  const current = currentGeneration()
  holdFocus()
  await retry()
  await restoreFocus(current)
}

/** 押印・スキップが通らなかった。件数は減らさず、取り直して表示と操作可否を合わせる。 */
async function reloadAfterFailure(current: number) {
  if (!isCurrent(current)) return
  await loadContent()
  await restoreFocus(current)
}

async function onConfirm() {
  const seal = defaultSeal.value
  if (!seal || loadingSeals.value || !canAct.value || busy.value || waitingTurn.value) return
  // 送る対象と世代は開始時に固定する。
  const documentId = Number(props.item.id)
  const current = currentGeneration()
  holdFocus()
  stamping.value = true
  let failed = false
  let outOfTurn = false
  /** 順番待ちの理由を画面内に出したか（出していれば、後から閉じてもトーストで繰り返さない）。 */
  let shownInline = false
  try {
    await stampDocument(documentId, { sealId: seal.sealId, sealVariant: seal.variant })
    showSuccess(t('swipeWidgets.actionRequired.circulationModal.stampSuccess'))
    if (isCurrent(current)) {
      emit('confirmed')
      emit('update:visible', false)
    }
  } catch (err) {
    failed = true
    // 順番待ちは画面内の案内で知らせる（トーストと重ねない）。
    outOfTurn = parseApiError(err).code === 'CIRCULATION_008'
    if (outOfTurn) {
      if (isCurrent(current)) {
        waitingTurn.value = true
        shownInline = true
      }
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
  if (!shownInline) showError(t('swipeWidgets.actionRequired.circulationModal.waitingTurn'))
  else if (isCurrent(current) && notFound.value) showError(t('swipeWidgets.actionRequired.circulationModal.stampError'))
}

function openSkipConfirmation() {
  if (!canAct.value || busy.value) return
  confirmingSkip.value = true
}

function cancelSkipConfirmation() {
  if (skipping.value) return
  confirmingSkip.value = false
}

async function onSkipConfirm() {
  if (!confirmingSkip.value || !canAct.value || busy.value) return
  const documentId = Number(props.item.id)
  const current = currentGeneration()
  holdFocus()
  skipping.value = true
  let failed = false
  try {
    await skipStamp(documentId)
    showSuccess(t('circulation.detail.skip.success'))
    if (isCurrent(current)) {
      emit('confirmed')
      emit('update:visible', false)
    }
  } catch (err) {
    failed = true
    if (isCurrent(current)) confirmingSkip.value = false
    if (!isNotifiedByUseApi(err)) showError(t('circulation.detail.skip.failed'))
  } finally {
    skipping.value = false
  }
  if (failed) await reloadAfterFailure(current)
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
    discard()
    // 閉じる間は中身を消さない（閉じる動きの途中で空にしない）。次に開くときに消す。
    if (visible) {
      confirmingSkip.value = false
      waitingTurn.value = false
      reload()
    }
  },
  { immediate: true },
)

// 404 になったら、開いていたスキップ確認も閉じる。フォーカス先が内容と一緒に消えたら戻す。
watch(notFound, (value) => {
  if (!value) return
  confirmingSkip.value = false
  restoreFocus(currentGeneration())
})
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
      <CirculationConfirmContent
        :item="item"
        :detail="detail"
        :attachments="attachments"
        :not-found="notFound"
        :state-message="stateMessage"
        :detail-loading="detailLoading"
        :attachments-loading="attachmentsLoading"
        :recipients-loading="recipientsLoading"
        :detail-failed="detailFailed"
        :attachments-failed="attachmentsFailed"
        :recipients-failed="recipientsFailed"
        :is-downloading="attachmentDownload.isDownloading"
        @retry="onRetry"
        @download="attachmentDownload.download(Number(item.id), $event)"
      />

      <CirculationConfirmSealNotice
        v-if="canAct"
        :loading="loadingSeals"
        :failed="sealLoadFailed"
        :has-seal="hasSeal"
        @navigate="close"
      />
    </div>

    <template #footer>
      <CirculationConfirmActions
        :can-act="canAct"
        :dismiss-only="dismissOnly"
        :confirming-skip="confirmingSkip"
        :has-seal="hasSeal"
        :busy="busy"
        :stamping="stamping"
        :skipping="skipping"
        :stamp-blocked="waitingTurn || loadingSeals"
        @close="close"
        @stamp="onConfirm"
        @open-skip="openSkipConfirmation"
        @cancel-skip="cancelSkipConfirmation"
        @skip="onSkipConfirm"
      />
    </template>
  </Dialog>
</template>
