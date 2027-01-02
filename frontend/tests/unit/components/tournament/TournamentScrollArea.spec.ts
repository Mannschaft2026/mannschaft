import { describe, expect, it } from 'vitest'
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
