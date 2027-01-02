import type { Ref } from 'vue'

/**
 * 全面の案内を出している間、裏の画面を操作できないようにする（F10.1。CMP-261224-2207）。
 *
 * - body 直下の要素（teleport されたダイアログなど。後から増えた分も）を inert にする。トーストと、
 *   `data-keep-above-overlay` を付けた最前面の帯（サポート閲覧中のバナー）は残す。
 * - PrimeVue のダイアログは document の keydown で Esc・Enter を受けるため、window の捕捉段階で止める
 *   （既定の動作は止めないので、案内のリンクは Enter で開ける）。
 * - フォーカスを案内へ移し、外れるときに元へ戻す。
 */
export function useBlockBehindOverlay(overlay: Ref<HTMLElement | null>, focusTarget: Ref<HTMLElement | null>): void {
  const blocked = new Set<Element>()
  let observer: MutationObserver | null = null
  let previousFocus: HTMLElement | null = null

  function block(): void {
    for (const element of document.body.children) {
      if (element.hasAttribute('data-keep-above-overlay')) continue
      if (element.contains(overlay.value) || element.hasAttribute('inert')) continue
      if (element.matches('.p-toast') || element.querySelector('.p-toast') !== null) continue
      element.setAttribute('inert', '')
      blocked.add(element)
    }
  }
  function stopKeys(event: KeyboardEvent): void {
    if (event.key === 'Escape' || event.key === 'Enter') event.stopPropagation()
  }

  onMounted(() => {
    previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null
    window.addEventListener('keydown', stopKeys, true)
    block()
    observer = new MutationObserver(block)
    observer.observe(document.body, { childList: true })
    focusTarget.value?.focus()
  })
  onUnmounted(() => {
    observer?.disconnect()
    window.removeEventListener('keydown', stopKeys, true)
    blocked.forEach((element) => element.removeAttribute('inert'))
    blocked.clear()
    if (previousFocus?.isConnected) previousFocus.focus()
  })
}
