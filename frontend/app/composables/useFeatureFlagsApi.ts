import { requestWithTimeout } from '~/utils/requestTimeout'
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
    const res = await requestWithTimeout(signal =>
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
   */
  async function getAnonymousFlags(): Promise<PublicFeatureFlag[]> {
    const res = await requestWithTimeout(signal =>
      api<AnonymousFlagsResponse>('/api/v1/public/feature-flags', { signal }),
    )
    return (res.data ?? []).map(flag => ({ flagKey: flag.flagKey ?? '', enabled: flag.enabled === true }))
  }

  return { getPublicFlags, getAnonymousFlags }
}
