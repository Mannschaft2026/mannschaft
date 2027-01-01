/** 2回目以降の呼び出しを無視する。確認ダイアログは閉じる動きの間も「はい」を押せるため、確認1回につき実行を1回にする。 */
export function once<T>(action: () => T): () => T | undefined {
  let done = false
  return () => {
    if (done) return undefined
    done = true
    return action()
  }
}
