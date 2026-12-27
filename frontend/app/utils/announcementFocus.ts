import { nextTick } from 'vue'

const PIN_BUTTON = '[data-testid="announcement-pin"]'

/**
 * ピン操作で一覧が並べ替わっても、操作したピンボタンにフォーカスを残す。
 *
 * 並べ替えで行の DOM ノードが移動するとブラウザは blur し、フォーカスが BODY に落ちる。
 * 操作前にフォーカスが当該行のピンボタンにあった場合だけ、並べ替え後に同じ行のボタンへ戻す。
 * 利用者が別の場所へ移動していた場合（activeElement が body 以外）は奪わない。
 *
 * @param id  announcement_feed ID
 * @param run 実際のピン切り替え処理
 */
export async function runKeepingPinFocus(id: number, run: () => Promise<void>): Promise<void> {
  const hadFocus = typeof document !== 'undefined'
    && (document.activeElement as HTMLElement | null)
      ?.closest<HTMLElement>(`[data-announcement-id="${id}"]`) != null
    && document.activeElement?.matches(PIN_BUTTON) === true
  try {
    await run()
  } finally {
    if (hadFocus) {
      await nextTick()
      if (document.activeElement === document.body || document.activeElement === null) {
        document.querySelector<HTMLElement>(`[data-announcement-id="${id}"] ${PIN_BUTTON}`)
          ?.focus({ preventScroll: true })
      }
    }
  }
}

const ITEM = '[data-announcement-item]'
const REMOVE_BUTTON = '[data-testid="announcement-remove"]'

/**
 * 解除(×)で行が消えても、フォーカスを BODY に落とさない。
 *
 * 確認ダイアログを開く前（×にフォーカスがある時点）に呼び、返った関数で解除処理を包む。
 * 移動先は、同じ位置に繰り上がった次の行の×、無ければ前の行の×（×の無い行は行そのもの）、
 * 行が無ければ見出し。操作前に×にフォーカスが無かった場合や、行が消えなかった場合、
 * 利用者が別の場所へ移動していた場合は奪わない。
 *
 * @param id announcement_feed ID
 */
export function captureRemoveFocus(id: number): (run: () => Promise<void>) => Promise<void> {
  const active = typeof document === 'undefined' ? null : document.activeElement
  const row = active?.matches(REMOVE_BUTTON)
    ? active.closest<HTMLElement>(`[data-announcement-id="${id}"]`)
    : null
  const list = row?.closest<HTMLElement>('[data-announcement-list]')
  if (!row || !list) return run => run()
  const index = [...list.querySelectorAll(ITEM)].indexOf(row)

  return async (run) => {
    // 承認時点のフォーカスは確認ダイアログ内。閉じ切る前に解除が終わる場合があるので覚えておく
    const dialog = document.activeElement?.closest('.p-confirmdialog')
    await run()
    await nextTick()
    const current = document.activeElement
    const lost = !current || current === document.body || !current.isConnected || dialog?.contains(current)
    if (!list.isConnected || row.isConnected || !lost) return
    const rows = list.querySelectorAll<HTMLElement>(ITEM)
    const next = rows[Math.min(index, rows.length - 1)]
    const target = next?.querySelector<HTMLElement>(REMOVE_BUTTON)
      ?? next
      ?? list.querySelector<HTMLElement>('[data-announcement-heading]')
    target?.focus({ preventScroll: true })
  }
}
