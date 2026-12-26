/**
 * ダイアログの取得の共通の入口（陣 A4-7 T8a。CMP-261217-2355）。失敗が 403/404 なら、子ページの主 API と同じく
 * `useScopeNotFound().markIfDenied` へ渡して親の画面を「見つかりません」にする。失敗はそのまま投げ直すので、
 * 呼び出し側の失敗の表示は変わらない。
 *
 * 不変条件: 失効した要求は、`markIfDenied` を含むどの副作用も起こさない。`isSuperseded` はスコープ離脱だけでなく、
 * 要求が古い（閉じた・開き直した・後の要求が始まった・操作が失効した）ことも含めて返す。既定値を置かないのは、
 * 呼び出し側に必ず指定させるため。画面の世代は `markIfDenied` が確かめる。
 */
export function useScopeFetch() {
  const { markIfDenied } = useScopeNotFound()
  return async function scopeFetch<T>(fetcher: () => Promise<T>, isSuperseded: () => boolean): Promise<T> {
    try {
      return await fetcher()
    }
    catch (error) {
      if (!isSuperseded()) markIfDenied(error)
      throw error
    }
  }
}
