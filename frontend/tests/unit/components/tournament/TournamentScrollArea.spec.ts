import { describe, expect, it, vi } from 'vitest'
import { h } from 'vue'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import TournamentScrollArea from '~/components/tournament/TournamentScrollArea.vue'

/**
 * CMP-261216-1827 確認アリシゼーション D（vitest。テスト環境の UI 言語は en）:
 * スマホ幅で表（順位表・トーナメント表）が横にはみ出すとき、横に送れることが目と読み上げで分かる。
 *   - はみ出すときだけ案内の文言を出し、送れる領域はキーボードで focus でき、案内を説明（aria-describedby）に持つ
 *   - 右にまだ続きがあるあいだは右端に影を出し、右端まで送ったら消す
 */
function setBox(el: HTMLElement, box: { scrollWidth: number, clientWidth: number, scrollLeft?: number }) {
  Object.defineProperty(el, 'scrollWidth', { configurable: true, value: box.scrollWidth })
  Object.defineProperty(el, 'clientWidth', { configurable: true, value: box.clientWidth })
  el.scrollLeft = box.scrollLeft ?? 0
  Object.defineProperty(el, 'scrollLeft', { configurable: true, writable: true, value: box.scrollLeft ?? 0 })
  el.dispatchEvent(new Event('scroll'))
}

const mountArea = (target?: string) => mountSuspended(TournamentScrollArea, {
  props: { label: 'Standings', ...(target ? { target } : {}) },
  slots: { default: () => h('div', { class: 'inner-scroller' }, [h('table', 'x')]) },
})

describe('D 横に送れる手がかり（TournamentScrollArea）', () => {
  it('はみ出さないときは案内も影も出さない', async () => {
    const w = await mountArea()
    const scroller = w.find('[data-testid="scroll-area"]').element as HTMLElement
    setBox(scroller, { scrollWidth: 300, clientWidth: 300 })
    await nextTick()
    expect(w.find('[data-testid="scroll-hint"]').exists()).toBe(false)
    expect(w.find('[data-testid="scroll-shadow"]').exists()).toBe(false)
  })

  it('はみ出すときは案内を出し、領域は focus でき、案内を読み上げの説明に持つ', async () => {
    const w = await mountArea()
    const scroller = w.find('[data-testid="scroll-area"]').element as HTMLElement
    setBox(scroller, { scrollWidth: 499, clientWidth: 328 })
    await nextTick()
    const hint = w.find('[data-testid="scroll-hint"]')
    expect(hint.text()).toBe('Scroll sideways to see more')
    expect(scroller.getAttribute('tabindex')).toBe('0')
    expect(scroller.getAttribute('role')).toBe('region')
    expect(scroller.getAttribute('aria-label')).toBe('Standings')
    expect(scroller.getAttribute('aria-describedby')).toBe(hint.attributes('id'))
    expect(w.find('[data-testid="scroll-shadow"]').exists()).toBe(true)
  })

  it('右端まで送ったら影を消す（案内は残す）', async () => {
    const w = await mountArea()
    const scroller = w.find('[data-testid="scroll-area"]').element as HTMLElement
    setBox(scroller, { scrollWidth: 499, clientWidth: 328, scrollLeft: 171 })
    await nextTick()
    expect(w.find('[data-testid="scroll-hint"]').exists()).toBe(true)
    expect(w.find('[data-testid="scroll-shadow"]').exists()).toBe(false)
  })

  it('target を渡すと、中の部品（DataTable の横送りの箱）を送る領域として扱う', async () => {
    const w = await mountArea('.inner-scroller')
    const inner = w.find('.inner-scroller').element as HTMLElement
    setBox(inner, { scrollWidth: 499, clientWidth: 328 })
    await nextTick()
    expect(w.find('[data-testid="scroll-hint"]').exists()).toBe(true)
    expect(inner.getAttribute('tabindex')).toBe('0')
    expect(inner.getAttribute('aria-label')).toBe('Standings')
  })
})

describe('D 横に送れる手がかりの付け外しと後始末（TournamentScrollArea）', () => {
  it('はみ出しが解けたら、region・tabindex・説明を外し、案内と影も消す', async () => {
    const w = await mountArea()
    const scroller = w.find('[data-testid="scroll-area"]').element as HTMLElement
    setBox(scroller, { scrollWidth: 499, clientWidth: 328 })
    await nextTick()
    expect(scroller.getAttribute('tabindex')).toBe('0')
    setBox(scroller, { scrollWidth: 328, clientWidth: 328 })
    await nextTick()
    for (const a of ['role', 'aria-label', 'tabindex', 'aria-describedby']) expect(scroller.hasAttribute(a)).toBe(false)
    expect(w.find('[data-testid="scroll-hint"]').exists()).toBe(false)
    expect(w.find('[data-testid="scroll-shadow"]').exists()).toBe(false)
  })

  it('unmount で scroll・resize の listener と ResizeObserver を外す', async () => {
    const disconnect = vi.fn()
    const observe = vi.fn()
    vi.stubGlobal('ResizeObserver', class { observe = observe; disconnect = disconnect; unobserve = vi.fn() })
    const removeWindow = vi.spyOn(window, 'removeEventListener')
    try {
      const w = await mountArea()
      const scroller = w.find('[data-testid="scroll-area"]').element as HTMLElement
      const removeScroller = vi.spyOn(scroller, 'removeEventListener')
      expect(observe).toHaveBeenCalled()
      w.unmount()
      expect(disconnect).toHaveBeenCalled()
      expect(removeScroller).toHaveBeenCalledWith('scroll', expect.any(Function))
      expect(removeWindow).toHaveBeenCalledWith('resize', expect.any(Function))
    }
    finally {
      removeWindow.mockRestore()
      vi.unstubAllGlobals()
    }
  })

  it('中の表の大きさが変わったら（ResizeObserver の通知）測り直す', async () => {
    let notify: () => void = () => {}
    vi.stubGlobal('ResizeObserver', class {
      constructor(cb: () => void) { notify = cb }
      observe = vi.fn()
      disconnect = vi.fn()
      unobserve = vi.fn()
    })
    try {
      const w = await mountArea()
      const scroller = w.find('[data-testid="scroll-area"]').element as HTMLElement
      Object.defineProperty(scroller, 'scrollWidth', { configurable: true, value: 499 })
      Object.defineProperty(scroller, 'clientWidth', { configurable: true, value: 328 })
      notify()
      await nextTick()
      expect(w.find('[data-testid="scroll-hint"]').exists()).toBe(true)
    }
    finally {
      vi.unstubAllGlobals()
    }
  })
})
