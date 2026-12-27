import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/** CMP-261224-1648: 確認ダイアログが閉じるまでの間に連打されても、処理は 1 回だけ行う。 */
const { require } = vi.hoisted(() => ({ require: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require }))

describe('useConfirmDialog', () => {
  beforeEach(() => require.mockReset())

  it('「はい」を連打しても onAccept は 1 回だけ呼ぶ', () => {
    const onAccept = vi.fn()
    useConfirmDialog().confirmAction({ message: 'm', onAccept })
    const { accept } = require.mock.calls[0]![0]
    accept()
    accept()
    expect(onAccept).toHaveBeenCalledTimes(1)
  })

  it('開き直した確認では、もう一度呼べる', () => {
    const onAccept = vi.fn()
    const { confirmAction } = useConfirmDialog()
    confirmAction({ message: 'm', onAccept })
    confirmAction({ message: 'm', onAccept })
    for (const [options] of require.mock.calls) options.accept()
    expect(onAccept).toHaveBeenCalledTimes(2)
  })
})
