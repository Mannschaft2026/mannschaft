import { isScopeNotFound } from '~/utils/loadError'

/**
 * 権限グループの GET の共通の入口（陣 A4-7 T8a。CMP-261217-2355）。一覧（`usePermissionGroupList` の `loadError` と
 * `useDialogRetention`）のほかの GET は、すべてここを通す。
 *
 * 不変条件: どの経路の 403・404 も同じに扱う。`onDenied` で入力を捨てて操作可否を取り直し、子ページの主 API と同じく
 * `useScopeNotFound().markIfDenied` へ渡して親の画面を「見つかりません」にする（`markPage: false` は親がシェルの子で
 * ない画面）。失敗はそのまま投げ直す。
 *
 * 並行取得のほかが先に一時的に失敗した後の 403・404 は、入力を捨てて親に確かめ直させるが、ページ全体の判定
 * （`markIfDenied`）は親の主 API に任せる（呼び出しごとの `marksPage`）。
 *
 * 失効した要求は、どの副作用も起こさない。`isSuperseded` はスコープ離脱だけでなく、要求が古い（閉じた・開き直した・
 * 後の要求が始まった・操作が失効した）ことも含めて返す。`onDenied`・`isSuperseded` に既定値を置かないのは、
 * 呼び出し側に必ず指定させるため。画面の世代は `markIfDenied` が確かめる。
 */
export function useScopeFetch(onDenied: () => void, { markPage = true }: { markPage?: boolean } = {}) {
  const { markIfDenied } = useScopeNotFound()
  return async function scopeFetch<T>(
    fetcher: () => Promise<T>,
    isSuperseded: () => boolean,
    marksPage: () => boolean = () => true,
  ): Promise<T> {
    try {
      return await fetcher()
    }
    catch (error) {
      if (!isSuperseded() && isScopeNotFound(error)) {
        if (markPage && marksPage()) markIfDenied(error)
        onDenied()
      }
      throw error
    }
  }
}
