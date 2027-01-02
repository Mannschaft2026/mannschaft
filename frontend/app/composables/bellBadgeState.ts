/**
 * ベルの未読件数の共有状態。
 *
 * useAuthStore がログアウト時に使うので、API や他のストアを読み込まない（読み込むと、認証ストアを使う全画面へ
 * 通知 API まで連鎖する。件数を取り直す側は useBellBadge）。
 */

/** 件数と、それを取り直した要求の番号。どの画面から取り直しても順序が分かるよう、番号も共有する。 */
export function bellBadgeState() {
  return {
    count: useState<number>('badge:notifCount', () => 0),
    latest: useState<number>('badge:notifRequest', () => 0),
  }
}

/** 0 にする。番号も進め、先に出した要求の応答が後から届いても戻さない。 */
export function resetBellBadgeState({ count, latest }: ReturnType<typeof bellBadgeState>): void {
  latest.value += 1
  count.value = 0
}

/**
 * 前の利用者の件数を捨てる（ログアウト時に useAuthStore から呼ぶ）。
 *
 * 件数は Nuxt アプリの useState にあるので、アプリの外（ストアだけを動かす場面）では捨てるものが無い。
 */
export function clearBellBadge(): void {
  tryUseNuxtApp()?.runWithContext(() => resetBellBadgeState(bellBadgeState()))
}
