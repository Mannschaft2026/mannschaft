import type {
  CirculationAttachment,
  CirculationDocumentDetail,
  CirculationRecipient,
} from '~/types/circulation'
import type { ScopeTabType } from '~/types/dashboard-scope'
import type { ElectronicSeal } from '~/types/seal'
import { parseApiError } from '~/utils/apiError'

/** 表示する回覧。 */
export interface CirculationConfirmTarget {
  documentId: number
  scopeType: ScopeTabType
  scopeId: string
}

/**
 * 回覧の確認モーダルが表示する内容の取得状態（本体・添付・あて先・印鑑）。
 *
 * - 本体を取り、成功してから添付一覧とあて先を並行で取る。印鑑の一覧は独立して取る
 * - 表示する回覧が変わるたびに世代を進め、古い世代の応答は反映しない
 * - 404（不在と閲覧不可は同一応答）は終端。前の内容と失敗表示を残さず、取り直さない
 */
export function useCirculationConfirmContent(
  target: () => CirculationConfirmTarget,
  userId: () => number | null,
) {
  const { getSeals } = useSealApi()
  const { getScopedCirculation, getAttachments, getRecipients } = useCirculationApi()
  const attachmentDownload = useCirculationAttachmentDownload()

  const seals = ref<ElectronicSeal[]>([])
  const loadingSeals = ref(false)
  /** 印鑑一覧の取得に失敗した（印鑑 0 件とは区別する）。 */
  const sealLoadFailed = ref(false)
  // null は「まだ取れていない」。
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
  let generation = 0

  async function loadSeals() {
    const id = userId()
    if (id === null) return
    const current = generation
    loadingSeals.value = true
    try {
      const res = await getSeals(id)
      if (current !== generation) return
      seals.value = res
    } catch {
      if (current === generation) sealLoadFailed.value = true
    } finally {
      if (current === generation) loadingSeals.value = false
    }
  }

  /** 表示していた内容・取得中・失敗の印を消す。 */
  function clearContent() {
    detail.value = null
    attachments.value = null
    recipients.value = null
    detailLoading.value = false
    attachmentsLoading.value = false
    recipientsLoading.value = false
    detailFailed.value = false
    attachmentsFailed.value = false
    recipientsFailed.value = false
  }

  /** 読めない回覧。前に表示した内容と、取得中の添付の保存を捨てる。 */
  function markNotFound() {
    notFound.value = true
    clearContent()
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
    const { documentId, scopeType, scopeId } = target()
    detailLoading.value = true
    try {
      const res = await getScopedCirculation(
        scopeType === 'TEAM' ? 'team' : 'organization',
        scopeId,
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

  /** 失敗した取得だけをやり直す。取得中のものは重ねない。 */
  async function retry() {
    if (notFound.value) return
    const current = generation
    const { documentId } = target()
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
  }

  /** 取得中の応答と、添付の保存を捨てる。 */
  function discard() {
    generation++
    attachmentDownload.invalidate()
  }

  /** 前に表示した内容を消して取り直す。 */
  function reload() {
    seals.value = []
    loadingSeals.value = false
    sealLoadFailed.value = false
    clearContent()
    notFound.value = false
    loadSeals()
    loadContent()
  }

  onBeforeUnmount(discard)

  return {
    seals,
    loadingSeals,
    sealLoadFailed,
    detail,
    attachments,
    recipients,
    detailLoading,
    attachmentsLoading,
    recipientsLoading,
    detailFailed,
    attachmentsFailed,
    recipientsFailed,
    notFound,
    attachmentDownload,
    /** 今の世代。非同期の処理の開始時に控え、isCurrent で照合する。 */
    currentGeneration: () => generation,
    isCurrent: (value: number) => value === generation,
    loadContent,
    retry,
    reload,
    discard,
  }
}
