// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { focusPageHeadingWhenReady } from './focusHandover'

/**
 * CMP-261010-1128 修正の第3回検分（Codex）低-3（FE 試練）: `focusPageHeadingWhenReady()` の待機と後始末。
 * 偽タイマー（setTimeout・clearTimeout だけ）と実際の DOM 操作で固定する。MutationObserver は happy-dom の実物。
 *
 * 契約（utils/focusHandover.ts）:
 * - 呼んだ時点で見出し（`h1`、または「見つかりません」の h2）があり、フォーカスが失われていれば即座に移す。
 * - 無ければ描かれるまで待ち、描かれたら移す（MutationObserver）。
 * - 待機中に利用者がどこかへフォーカスを置いたら（focusin）待機をやめる。その後その要素が消えて BODY に落ちても、再開しない。
 * - 10 秒（PAGE_HEADING_WAIT_MS）で待機をやめる。
 * - 戻り値の関数で待機をやめられる（呼び出し側のアンマウント・世代の失効で使う）。
 */

/** 描画の後の MutationObserver の通知を流す（happy-dom はマイクロタスクで通知する）。 */
async function flushMutations() {
  for (let i = 0; i < 3; i++) await Promise.resolve()
  await new Promise<void>(r => queueMicrotask(r))
}

function addHeading(text = 'Heading'): HTMLElement {
  const wrap = document.createElement('div')
  const h1 = document.createElement('h1')
  h1.textContent = text
  wrap.appendChild(h1)
  document.body.appendChild(wrap)
  return h1
}

let stop: (() => void) | undefined
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  document.body.innerHTML = ''
  ;(document.activeElement as HTMLElement | null)?.blur?.()
})
afterEach(() => {
  stop?.()
  stop = undefined
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('focusPageHeadingWhenReady の待機と後始末（検分3 低-3）', () => {
  it('呼んだ時点で h1 があり、フォーカスが失われていれば即座に移す（tabindex="-1" を補う）', () => {
    const h1 = addHeading()
    stop = focusPageHeadingWhenReady()
    expect(document.activeElement).toBe(h1)
    expect(h1.getAttribute('tabindex')).toBe('-1')
  })

  it('呼んだ時点で h1 が無く、後から描かれたら、描かれた後に h1 へ移る', async () => {
    stop = focusPageHeadingWhenReady()
    expect(document.activeElement).toBe(document.body)
    vi.advanceTimersByTime(3_000)
    const h1 = addHeading()
    await flushMutations()
    expect(document.activeElement).toBe(h1)
  })

  it('10 秒の手前（9.999 秒）に描かれたら移る（対照）', async () => {
    stop = focusPageHeadingWhenReady()
    vi.advanceTimersByTime(9_999)
    const h1 = addHeading()
    await flushMutations()
    expect(document.activeElement).toBe(h1)
  })

  it('10 秒が過ぎてから h1 が描かれても移らない', async () => {
    stop = focusPageHeadingWhenReady()
    vi.advanceTimersByTime(10_001)
    addHeading()
    await flushMutations()
    expect(document.activeElement).toBe(document.body)
  })

  it('待機中に利用者が別の要素へ移したら、後から h1 が描かれても移らない', async () => {
    stop = focusPageHeadingWhenReady()
    const elsewhere = document.createElement('button')
    document.body.appendChild(elsewhere)
    elsewhere.focus()
    await flushMutations()
    addHeading()
    await flushMutations()
    expect(document.activeElement).toBe(elsewhere)
  })

  it('待機中に利用者が別の要素へ移した後、その要素が消えて BODY に落ちても、待機を再開しない（後から描かれた h1 へ移らない）', async () => {
    stop = focusPageHeadingWhenReady()
    const elsewhere = document.createElement('button')
    document.body.appendChild(elsewhere)
    elsewhere.focus()
    elsewhere.remove()
    expect(document.activeElement).toBe(document.body)
    await flushMutations()
    addHeading()
    await flushMutations()
    expect(document.activeElement).toBe(document.body)
  })

  it('戻り値の関数で待機をやめたら（アンマウント・世代の失効）、後から h1 が描かれても移らない', async () => {
    const cancel = focusPageHeadingWhenReady()
    cancel()
    addHeading()
    await flushMutations()
    expect(document.activeElement).toBe(document.body)
  })

  it('待機をやめた後はタイマー・リスナを残さない（偽タイマーに保留が無い）', () => {
    const cancel = focusPageHeadingWhenReady()
    expect(vi.getTimerCount()).toBe(1)
    cancel()
    expect(vi.getTimerCount()).toBe(0)
  })

  it('h1 が見つかって移った後はタイマーを残さない', async () => {
    stop = focusPageHeadingWhenReady()
    addHeading()
    await flushMutations()
    expect(vi.getTimerCount()).toBe(0)
  })
})
