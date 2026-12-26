/**
 * 非同期応答から得た識別子・状態は、取得を始めたときのスコープが今も同じときだけ反映する（陣 A4-7 T8a。CMP-261217-2355）。
 * 最初の `await` より前に呼び、返った関数が true の間だけ状態へ書く。同じスコープの中の新旧は、呼び出し側の要求番号で比べる。
 */
export function captureScope(scope: () => string): () => boolean {
  const started = scope()
  return () => scope() === started
}
