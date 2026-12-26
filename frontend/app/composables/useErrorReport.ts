import { safeDiagnosticUrl } from '~/utils/diagnostic-url'
import { isMaintenanceRejection } from '~/utils/maintenance'

export interface ErrorReportState {
  visible: boolean
  // true: 詳細パネルを展開表示。false: 右上の小さいバッジのみ（操作要素を塞がないための既定値）。
  // CMP-260920-1042: 自動展開したパネルが操作ボタンを物理的に覆いクリックを塞いでいたため、
  // 自動では展開せずバッジのみ表示し、利用者がクリックしたときだけ展開する設計に変更。
  expanded: boolean
  submitting: boolean
  submitted: boolean
  commentSent: boolean
  errorMessage: string
  stackTrace: string
  pageUrl: string
  userAgent: string
  requestId: string
  context: string
}

// ダイアログを一定時間内に何度も開かないためのクールダウン (ms)
const ERROR_REPORT_COOLDOWN_MS = 60_000
let _lastReportShownAt = 0

/**
 * 保護者同意待ちか。本人復元前（ppc=true のトークンだけがある）も含める。
 * 同意待ちでは BE の同意ゲートが /api/v1/error-reports を 403 AUTH_070 で塞ぐため、
 * 送信しても届かないのに「送信済み」と表示してしまう。報告の自動送信・追加コメント・静かな送信をすべて止める。
 */
function isErrorReportBlockedByParentalConsent(): boolean {
  const authStore = useAuthStore()
  return authStore.isPendingParentalConsent === true || isParentalConsentPendingToken(authStore.accessToken)
}

export const useErrorReport = () => {
  const state = useState<ErrorReportState>('errorReport', () => ({
    visible: false,
    expanded: false,
    submitting: false,
    submitted: false,
    commentSent: false,
    errorMessage: '',
    stackTrace: '',
    pageUrl: '',
    userAgent: '',
    requestId: '',
    context: '',
  }))

  const config = useRuntimeConfig()

  const capture = (
    error: unknown,
    meta?: { context?: string; apiUrl?: string; statusCode?: number; requestId?: string },
  ): void => {
    // メンテナンスで止められた要求は不具合ではない（呼び出し元が受けなかった失敗もここへ来る）
    if (isMaintenanceRejection(error)) return
    // 同意待ちは送信できないため、ダイアログも自動送信も出さない（コンソールにだけ残す）
    if (isErrorReportBlockedByParentalConsent()) {
      console.error('[ErrorReport] (skipped: parental consent pending)', error, meta)
      return
    }
    // 既に表示中、またはクールダウン中は無視
    if (state.value.visible) return
    const safeMeta = meta?.apiUrl ? { ...meta, apiUrl: safeDiagnosticUrl(meta.apiUrl) } : meta
    if (Date.now() - _lastReportShownAt < ERROR_REPORT_COOLDOWN_MS) {
      console.error('[ErrorReport] (suppressed by cooldown)', error, safeMeta)
      return
    }

    const err = error instanceof Error ? error : new Error(String(error))

    let errorMessage = err.message.slice(0, 1000)
    if (safeMeta?.statusCode && safeMeta?.apiUrl) {
      errorMessage = `[${safeMeta.statusCode}] ${safeMeta.apiUrl}: ${errorMessage}`.slice(0, 1000)
    }

    _lastReportShownAt = Date.now()
    state.value = {
      visible: true,
      // 自動では展開しない（バッジのみ）。操作ボタンを塞がないための既定挙動。
      expanded: false,
      submitting: false,
      submitted: false,
      commentSent: false,
      errorMessage,
      stackTrace: (err.stack ?? '').slice(0, 2000),
      pageUrl: safeDiagnosticUrl(typeof window !== 'undefined' ? window.location.href : undefined),
      userAgent: typeof navigator !== 'undefined' ? navigator.userAgent : '',
      requestId: meta?.requestId ?? '',
      context: meta?.context ?? '',
    }

    console.error('[ErrorReport]', err, safeMeta)

    // Auto-submit immediately (fire & forget)
    _sendReport()
  }

  const _sendReport = async (userComment?: string): Promise<void> => {
    if (state.value.submitting) return
    // 追加コメント送信も同様（送信済み表示にしない）
    if (isErrorReportBlockedByParentalConsent()) return

    state.value.pageUrl = safeDiagnosticUrl(state.value.pageUrl)
    state.value.submitting = true

    try {
      const authStore = useAuthStore()

      await $fetch(`${config.public.apiBase}/api/v1/error-reports`, {
        method: 'POST',
        headers: authStore.accessToken ? { Authorization: `Bearer ${authStore.accessToken}` } : {},
        body: {
          errorMessage: state.value.errorMessage,
          stackTrace: state.value.stackTrace || undefined,
          pageUrl: state.value.pageUrl,
          userAgent: state.value.userAgent || undefined,
          userComment: userComment || undefined,
          userId: authStore.currentUser?.id ?? undefined,
          occurredAt: new Date().toISOString(),
          requestId: state.value.requestId || undefined,
          context: state.value.context || undefined,
        },
      })

      if (userComment) {
        state.value.commentSent = true
      } else {
        state.value.submitted = true
      }
    } catch {
      // Don't let error reporting cause more errors
      console.error('[ErrorReport] Failed to submit error report')
      if (!userComment) {
        state.value.submitted = true // hide submitting state even on failure
      }
    } finally {
      state.value.submitting = false
    }
  }

  /**
   * ダイアログを開かずにエラーをバックエンドへ送信する（ウィジェット用）
   * ネットワーク障害（サーバー停止・接続拒否）の場合は送信しない
   */
  const captureQuiet = (error: unknown, meta?: { context?: string; requestId?: string }): void => {
    if (import.meta.server) return
    if (isMaintenanceRejection(error)) return
    if (isErrorReportBlockedByParentalConsent()) return
    const err = error instanceof Error ? error : new Error(String(error))

    // ネットワーク障害はサーバーも落ちているため送信不要
    const msg = err.message.toLowerCase()
    if (
      msg.includes('failed to fetch') ||
      msg.includes('network error') ||
      msg.includes('err_connection_refused') ||
      msg.includes('<no response>')
    ) {
      console.warn('[ErrorReport:quiet] network error (skipped)', meta?.context)
      return
    }

    const authStore = useAuthStore()
    console.error('[ErrorReport:quiet]', { context: meta?.context }, err)
    $fetch(`${config.public.apiBase}/api/v1/error-reports`, {
      method: 'POST',
      headers: authStore.accessToken ? { Authorization: `Bearer ${authStore.accessToken}` } : {},
      body: {
        errorMessage: err.message.slice(0, 1000),
        stackTrace: err.stack?.slice(0, 2000) || undefined,
        pageUrl: safeDiagnosticUrl(
          typeof window !== 'undefined' ? window.location.href : undefined,
        ),
        userAgent: typeof navigator !== 'undefined' ? navigator.userAgent : '',
        userId: authStore.currentUser?.id ?? undefined,
        occurredAt: new Date().toISOString(),
        context: meta?.context || undefined,
        requestId: meta?.requestId || undefined,
      },
      // eslint-disable-next-line no-restricted-syntax -- エラー報告 POST 自体の失敗。ここで報告し直すと無限ループになるため握りつぶすのが正しい
    }).catch(() => {
      /* ログ送信失敗は無視 */
    })
  }

  const submitComment = (userComment: string): Promise<void> => {
    return _sendReport(userComment)
  }

  const close = (): void => {
    state.value.visible = false
    state.value.expanded = false
    state.value.submitting = false
    state.value.submitted = false
    state.value.commentSent = false
  }

  const expand = (): void => {
    state.value.expanded = true
  }

  const minimize = (): void => {
    state.value.expanded = false
  }

  return {
    state: readonly(state),
    capture,
    captureQuiet,
    submitComment,
    close,
    expand,
    minimize,
  }
}
