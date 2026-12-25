/**
 * 操作や承認で画面が入れ替わったときのフォーカスの引き継ぎ（CMP-261010-1128）。
 * 利用者が有効な要素に置いたフォーカスは奪わない。
 */

/** フォーカスが失われているか（BODY・null・DOM から外れた・disabled の要素）。 */
export function isFocusLost(): boolean {
  const active = document.activeElement
  return !active || active === document.body || !active.isConnected || active.matches(':disabled')
}

/** ページ本文の見出しが遅れて描かれる場合（本文側の読み込み）に待つ上限。 */
const PAGE_HEADING_WAIT_MS = 10_000

/**
 * ページ本文の主な見出し（h1。本文が「見つかりません」ならその見出し）へフォーカスを移す。
 * 見出しがまだ無ければ描かれるまで待つ。待つ間に利用者がどこかへフォーカスを置いたらやめる。
 * 戻り値は待つのをやめる関数。
 */
export function focusPageHeadingWhenReady(): () => void {
  const root = document.querySelector('main') ?? document.body
  const observer = new MutationObserver(attempt)
  const timer = setTimeout(stop, PAGE_HEADING_WAIT_MS)

  function stop() {
    observer.disconnect()
    clearTimeout(timer)
    document.removeEventListener('focusin', stop)
  }
  function attempt() {
    if (!isFocusLost()) {
      stop()
      return
    }
    const heading = root.querySelector<HTMLElement>('h1, [data-testid="scope-not-found"] h2')
    if (!heading) return
    stop()
    if (!heading.hasAttribute('tabindex')) heading.setAttribute('tabindex', '-1')
    heading.focus()
  }

  observer.observe(root, { childList: true, subtree: true })
  document.addEventListener('focusin', stop)
  attempt()
  return stop
}
