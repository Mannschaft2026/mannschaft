/**
 * ダイアログの取得の共通の入口（陣 A4-7 T8a。CMP-261217-2355）。失敗が 403/404 なら、子ページの主 API と同じく
 * `useScopeNotFound().markIfDenied` へ渡して親の画面を「見つかりません」にする。失敗はそのまま投げ直すので、
 * 呼び出し側の失敗の表示は変わらない。
 *
 * `isSuperseded` は、取得を始めたスコープをもう表示していないか（その場合は知らせない）。画面の世代は
 * `markIfDenied` が確かめる。
 */
export function useScopeFetch() {
  const { markIfDenied } = useScopeNotFound()
  return async function scopeFetch<T>(fetcher: () => Promise<T>, isSuperseded: () => boolean = () => false): Promise<T> {
    try {
      return await fetcher()
    }
    catch (error) {
      if (!isSuperseded()) markIfDenied(error)
      throw error
    }
  }
}
