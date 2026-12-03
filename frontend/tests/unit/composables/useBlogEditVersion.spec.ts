import { describe, it, expect, vi } from 'vitest'
import { useBlogEditVersion } from '~/composables/useBlogEditVersion'

/**
 * CMP-261202-1739 ブログ編集画面の楽観ロック状態。
 *
 * - AC-12: 自動保存と PUT が保持中の version を送り、成功ごとに応答の audit.version で保持値が更新される
 * - AC-13: 409 を受けたら競合を通知し、自動保存を止める（再読込は自動ではしない）
 */

const okResponse = (version: number) => ({ data: { audit: { version } } })
const conflictError = () => Object.assign(new Error('HTTP 409'), { statusCode: 409 })

function setup() {
  const update = vi.fn()
  const autoSave = vi.fn()
  const onConflict = vi.fn()
  const state = useBlogEditVersion({ update, autoSave, onConflict })
  return { update, autoSave, onConflict, state }
}

describe('useBlogEditVersion', () => {
  it('AC-12: 読込で取り込んだ version を PUT に送り、成功した応答の audit.version に更新する', async () => {
    const { update, state } = setup()
    state.adopt(okResponse(3))
    update.mockResolvedValue(okResponse(4))

    expect(await state.save(10, { title: 't', body: 'b' })).toBe('ok')
    expect(update).toHaveBeenCalledWith(10, { title: 't', body: 'b', version: 3 })
    expect(state.version.value).toBe(4)

    update.mockResolvedValue(okResponse(5))
    await state.save(10, { title: 't2', body: 'b2' })
    expect(update).toHaveBeenLastCalledWith(10, { title: 't2', body: 'b2', version: 4 })
    expect(state.version.value).toBe(5)
  })

  it('AC-12: 自動保存も version を送り（null を送らない）、成功した応答の audit.version に更新する', async () => {
    const { autoSave, state } = setup()
    state.adopt(okResponse(7))
    autoSave.mockResolvedValue(okResponse(8))

    expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('ok')
    expect(autoSave).toHaveBeenCalledWith(10, { title: 't', body: 'b', excerpt: null, version: 7 })
    expect(state.version.value).toBe(8)
  })

  it('AC-12: 自動保存で進んだ version を、続く PUT がそのまま使う', async () => {
    const { update, autoSave, state } = setup()
    state.adopt(okResponse(1))
    autoSave.mockResolvedValue(okResponse(2))
    update.mockResolvedValue(okResponse(3))

    await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })
    await state.save(10, { title: 't', body: 'b' })

    expect(update).toHaveBeenCalledWith(10, { title: 't', body: 'b', version: 2 })
    expect(state.version.value).toBe(3)
  })

  it('AC-12: version を取り込めていない（未読込）間は PUT も自動保存も送らない', async () => {
    const { update, autoSave, state } = setup()

    expect(await state.save(10, { title: 't', body: 'b' })).toBe('error')
    expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('skipped')
    expect(update).not.toHaveBeenCalled()
    expect(autoSave).not.toHaveBeenCalled()
  })

  it('AC-13: PUT が 409 なら競合を1回通知し、version は変えない', async () => {
    const { update, onConflict, state } = setup()
    state.adopt(okResponse(3))
    update.mockRejectedValue(conflictError())

    expect(await state.save(10, { title: 't', body: 'b' })).toBe('conflict')
    expect(state.conflict.value).toBe(true)
    expect(state.version.value).toBe(3)
    expect(onConflict).toHaveBeenCalledTimes(1)
  })

  it('AC-13: 自動保存が 409 なら競合を通知し、以降の自動保存は送らない', async () => {
    const { autoSave, onConflict, state } = setup()
    state.adopt(okResponse(3))
    autoSave.mockRejectedValueOnce(conflictError())

    expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('conflict')
    expect(onConflict).toHaveBeenCalledTimes(1)

    expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('skipped')
    expect(autoSave).toHaveBeenCalledTimes(1)
  })

  it('AC-13: 409 以外の失敗は競合にせず、自動保存は止めない', async () => {
    const { autoSave, onConflict, state } = setup()
    state.adopt(okResponse(3))
    autoSave.mockRejectedValueOnce(Object.assign(new Error('HTTP 500'), { statusCode: 500 }))

    expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('error')
    expect(state.conflict.value).toBe(false)
    expect(onConflict).not.toHaveBeenCalled()

    autoSave.mockResolvedValueOnce(okResponse(4))
    expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('ok')
  })

  it('AC-13: 読み込み直して競合を解けば、取り直した version で保存を再開できる', async () => {
    const { update, autoSave, state } = setup()
    state.adopt(okResponse(3))
    autoSave.mockRejectedValueOnce(conflictError())
    await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })

    state.adopt(okResponse(9))
    state.clearConflict()
    update.mockResolvedValue(okResponse(10))

    expect(await state.save(10, { title: 't', body: 'b' })).toBe('ok')
    expect(update).toHaveBeenCalledWith(10, { title: 't', body: 'b', version: 9 })
  })
})
