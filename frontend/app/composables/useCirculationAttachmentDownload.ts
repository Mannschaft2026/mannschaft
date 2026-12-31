import { isInfrastructureRateLimit } from '~/composables/useApi'
import type { CirculationAttachment } from '~/types/circulation'
import { parseApiError } from '~/utils/apiError'

/**
 * useApi がトーストで知らせ済みの失敗かどうか。
 * 5xx（CMP-261125-1951）と基盤のレート制限 429 は useApi が一元的に出すので、呼び出し側は重ねない。
 */
export function isNotifiedByUseApi(error: unknown): boolean {
  const { status } = parseApiError(error)
  if (status === undefined) return false
  return status >= 500
    || (status === 429 && isInfrastructureRateLimit((error as { data?: unknown }).data))
}

/**
 * 回覧添付の保存（詳細モーダルと確認モーダルで共用）。
 *
 * <p>表示を閉じる・切り替えるときは呼び出し側が {@code invalidate()} を呼ぶ。
 * それより前に始めた取得の応答では、保存も通知もしない。</p>
 */
export function useCirculationAttachmentDownload() {
  const { t } = useI18n()
  const { showError } = useNotification()
  const { getCirculationAttachmentDownloadUrl } = useCirculationApi()

  /** 保存用 URL を取得中の添付 ID（添付ごとに二重呼び出しを防ぐ）。 */
  const downloadingIds = ref(new Set<number>())
  let generation = 0

  function isDownloading(attachmentId: number): boolean {
    return downloadingIds.value.has(attachmentId)
  }

  /**
   * 同じタブで保存を始める。保存名と `attachment` 指定は署名付き URL 側が持つ。
   * URL を残さないため、要素は DOM に追加せず使い捨てる。
   */
  function startDownload(url: string) {
    const anchor = window.document.createElement('a')
    anchor.href = url
    anchor.click()
  }

  async function download(documentId: number, attachment: CirculationAttachment) {
    const attachmentId = attachment.id
    if (downloadingIds.value.has(attachmentId)) return
    const startedAt = generation
    downloadingIds.value.add(attachmentId)
    try {
      const res = await getCirculationAttachmentDownloadUrl(documentId, attachmentId)
      if (startedAt === generation) startDownload(res.data.downloadUrl)
    } catch (err) {
      if (startedAt === generation && !isNotifiedByUseApi(err)) {
        showError(t('circulation.detail.attachment.download_failed'))
      }
    } finally {
      if (startedAt === generation) downloadingIds.value.delete(attachmentId)
    }
  }

  /** 表示が切り替わった。取得中の応答を捨て、取得中の表示も持ち越さない。 */
  function invalidate() {
    generation++
    downloadingIds.value.clear()
  }

  return { isDownloading, download, invalidate }
}
