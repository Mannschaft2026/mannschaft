import { ofetch } from 'ofetch'
import { requestWithTimeout } from '~/utils/requestTimeout'
import { resolveApiBaseUrl } from '~/composables/useApiBaseUrl'
import type { components } from '~/types/generated'

type AnonymousFlagsResponse = components['schemas']['ApiResponseListPublicFeatureFlagResponse']

export interface PublicFeatureFlag {
  flagKey: string
  enabled: boolean
}

/**
 * 一般ユーザー向け公開フィーチャーフラグ読取API（Gate基盤工事①）。
 * 管理者専用の {@link useSystemAdminApi} とは別系統。認証済みユーザーなら誰でも呼べる。
 */
export function useFeatureFlagsApi() {
  const api = useApi()

  async function getPublicFlags(): Promise<PublicFeatureFlag[]> {
    const res = await requestWithTimeout((signal) =>
      api<{ data: PublicFeatureFlag[] }>('/api/v1/feature-flags', { signal }),
    )
    return res.data
  }

  /**
   * 未ログインでも読める公開フラグ（GET /api/v1/public/feature-flags。先行リリース A4-1）。
   *
   * 返るのは匿名で読んでよいキーだけ（現在は閉鎖キー `FEATURE_EXTENDED_SCOPE_ENABLED` の 1 件）。
   * 範囲外ルートの閉鎖判定（feature-gate ミドルウェア）が SSR・未ログインでも使う。
   * 取得失敗は握りつぶさず呼び出し元へ伝える。
   *
   * 共通クライアント `useApi` は通さず、認証不要の公開 API 用の薄い ofetch 呼び出しにする（先行リリース A4-2 検分指摘 2。
   * `useActivityPublicApi` と同じ方針）。この要求は起動時プラグイン（`plugins/extended-scope-closure.ts`）が LP を含む全画面で
   * 裏で取るもので、利用者の操作ではない。`useApi` の 5xx 共通トースト・エラー報告ダイアログ・認証セッションの監視は要らず、
   * 失敗のたびに操作と無関係な「サーバーエラー」を出してしまうため。失敗は握りつぶさず呼び出し元へ伝え、
   * プラグインが console.error に、feature-gate ミドルウェアが 503 として扱う。
   */
  async function getAnonymousFlags(): Promise<PublicFeatureFlag[]> {
    // 実行時設定は匿名取得のときだけ読む（認証付きの getPublicFlags だけを使う呼び出し元に Nuxt 実行時設定を要求しない）。
    const config = useRuntimeConfig()
    const res = await requestWithTimeout((signal) =>
      ofetch<AnonymousFlagsResponse>('/api/v1/public/feature-flags', {
        // SSR 時は NUXT_INTERNAL_API_BASE（絶対 URL）を優先する（docs/security/03_security_headers_and_csp.md §4.1）。
        baseURL: resolveApiBaseUrl(config),
        signal,
      }),
    )
    return (res.data ?? []).map((flag) => ({
      flagKey: flag.flagKey ?? '',
      enabled: flag.enabled === true,
    }))
  }

  return { getPublicFlags, getAnonymousFlags }
}
