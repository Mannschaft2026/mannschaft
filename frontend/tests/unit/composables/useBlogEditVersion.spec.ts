import { describe, it, expect, vi } from 'vitest'
import { useBlogEditVersion } from '~/composables/useBlogEditVersion'

/**
 * CMP-261202-1739 ブログ編集画面の楽観ロック状態。
 *
 * - AC-12: 自動保存と PUT が保持中の version を送り、成功ごとに応答の audit.version で保持値が更新される
 * - AC-13: 409 を受けたら競合を通知し、自動保存を止める（再読込は自動ではしない）
 * - 検分1: PATCH 系の応答の version が「保持値 + 1」のときだけ採用し、それ以外は競合として扱う
 * - 検分2: PUT・自動保存・PATCH は直列に送り、自分の操作どうしが重ならない
 */

const okResponse = (version: number) => ({ data: { audit: { version } } })
const conflictError = () => Object.assign(new Error('HTTP 409'), { statusCode: 409 })

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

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

  describe('PATCH 系の応答の version（検分1）', () => {
    it('応答の audit.version が保持値 + 1 なら採用し、競合にしない', async () => {
      const { onConflict, state } = setup()
      state.adopt(okResponse(3))

      await state.patch(() => Promise.resolve(okResponse(4)))

      expect(state.version.value).toBe(4)
      expect(state.conflict.value).toBe(false)
      expect(onConflict).not.toHaveBeenCalled()
    })

    it('public-visible の応答（data.version）も同じ規則で採用する', async () => {
      const { state } = setup()
      state.adopt(okResponse(3))

      await state.patch(() => Promise.resolve({ data: { publicVisible: false, version: 4 } }))

      expect(state.version.value).toBe(4)
      expect(state.conflict.value).toBe(false)
    })

    it('応答の version が保持値 + 1 でない（間に他者の更新が入った）なら採用せず、競合として通知して自動保存を止める', async () => {
      const { autoSave, onConflict, state } = setup()
      state.adopt(okResponse(1))

      await state.patch(() => Promise.resolve({ data: { publicVisible: false, version: 3 } }))

      expect(state.version.value).toBe(1)
      expect(state.conflict.value).toBe(true)
      expect(onConflict).toHaveBeenCalledTimes(1)
      expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('skipped')
      expect(autoSave).not.toHaveBeenCalled()
    })

    it('CMP-261230-1201: 応答の version が保持値と同じなら「変更なし・他者の更新なし」として競合にせず、自動保存を続けられる', async () => {
      const { autoSave, onConflict, state } = setup()
      state.adopt(okResponse(3))
      autoSave.mockResolvedValue(okResponse(4))

      await state.patch(() => Promise.resolve({ data: { postId: 10, version: 3 } }))

      expect(state.version.value).toBe(3)
      expect(state.conflict.value).toBe(false)
      expect(onConflict).not.toHaveBeenCalled()
      expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('ok')
      expect(autoSave).toHaveBeenCalledWith(10, { title: 't', body: 'b', excerpt: null, version: 3 })
    })

    it('CMP-261230-1201: 応答の version が保持値より小さければ、従来どおり競合として扱う', async () => {
      const { onConflict, state } = setup()
      state.adopt(okResponse(3))

      await state.patch(() => Promise.resolve({ data: { version: 2 } }))

      expect(state.version.value).toBe(3)
      expect(state.conflict.value).toBe(true)
      expect(onConflict).toHaveBeenCalledTimes(1)
    })

    it('応答に version が無ければ、検証できないので競合として扱う', async () => {
      const { onConflict, state } = setup()
      state.adopt(okResponse(1))

      await state.patch(() => Promise.resolve({ data: {} }))

      expect(state.conflict.value).toBe(true)
      expect(onConflict).toHaveBeenCalledTimes(1)
    })

    it('通信自体の失敗は呼び出し元へ投げ、version も競合も変えない', async () => {
      const { state } = setup()
      state.adopt(okResponse(1))

      await expect(state.patch(() => Promise.reject(new Error('network')))).rejects.toThrow('network')
      expect(state.version.value).toBe(1)
      expect(state.conflict.value).toBe(false)
    })
  })

  describe('直列化（検分2）', () => {
    it('PUT の通信中に自動保存が呼ばれたら見送る', async () => {
      const { update, autoSave, state } = setup()
      state.adopt(okResponse(1))
      const pending = deferred<ReturnType<typeof okResponse>>()
      update.mockReturnValueOnce(pending.promise)

      const saving = state.save(10, { title: 't', body: 'b' })
      expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('skipped')
      pending.resolve(okResponse(2))
      await saving

      expect(autoSave).not.toHaveBeenCalled()
      expect(state.version.value).toBe(2)
    })

    it('PATCH の通信中に自動保存が呼ばれたら見送る', async () => {
      const { autoSave, state } = setup()
      state.adopt(okResponse(1))
      const pending = deferred<ReturnType<typeof okResponse>>()

      const patching = state.patch(() => pending.promise)
      expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('skipped')
      pending.resolve(okResponse(2))
      await patching

      expect(autoSave).not.toHaveBeenCalled()
      expect(state.version.value).toBe(2)
    })

    it('Ctrl+S の連打: 通信中の保存が終わってから次の保存を、更新後の version で1回だけ送る', async () => {
      const { update, state } = setup()
      state.adopt(okResponse(1))
      const first = deferred<ReturnType<typeof okResponse>>()
      update.mockReturnValueOnce(first.promise).mockResolvedValueOnce(okResponse(3))

      const a = state.save(10, { title: 't', body: 'b' })
      await vi.waitFor(() => expect(update).toHaveBeenCalledTimes(1))
      const b = state.save(10, { title: 't', body: 'b' })
      const c = state.save(10, { title: 't', body: 'b' })
      expect(update).toHaveBeenCalledTimes(1)

      first.resolve(okResponse(2))
      expect(await Promise.all([a, b, c])).toEqual(['ok', 'ok', 'ok'])

      expect(update).toHaveBeenCalledTimes(2)
      expect(update.mock.calls.map(call => (call[1] as { version: number }).version)).toEqual([1, 2])
      expect(state.version.value).toBe(3)
      expect(state.conflict.value).toBe(false)
    })

    it('保存の本文は送信の時点の入力を使う（待っている間の入力を取りこぼさない）', async () => {
      const { update, state } = setup()
      state.adopt(okResponse(1))
      const first = deferred<ReturnType<typeof okResponse>>()
      update.mockReturnValueOnce(first.promise).mockResolvedValueOnce(okResponse(3))
      let current = 'v1'

      const a = state.save(10, () => ({ body: current }))
      await vi.waitFor(() => expect(update).toHaveBeenCalledTimes(1))
      current = 'v2'
      const b = state.save(10, () => ({ body: current }))
      first.resolve(okResponse(2))
      await Promise.all([a, b])

      expect(update).toHaveBeenLastCalledWith(10, { body: 'v2', version: 2 })
    })

    it('PATCH の通信中に始めた保存は、PATCH が終わって version を取り込んだ後に送る', async () => {
      const { update, state } = setup()
      state.adopt(okResponse(1))
      const patchPending = deferred<ReturnType<typeof okResponse>>()
      update.mockResolvedValueOnce(okResponse(3))

      const patching = state.patch(() => patchPending.promise)
      const saving = state.save(10, { title: 't', body: 'b' })
      expect(update).not.toHaveBeenCalled()
      patchPending.resolve(okResponse(2))
      await Promise.all([patching, saving])

      expect(update).toHaveBeenCalledWith(10, { title: 't', body: 'b', version: 2 })
      expect(state.version.value).toBe(3)
    })
  })
  describe('CMP-261206-0729 公開中の記事への自動保存（409 CMS_030）', () => {
    const autoSaveRejected = () => Object.assign(new Error('HTTP 409'), {
      statusCode: 409, data: { error: { code: 'CMS_030' } },
    })
    const versionConflict = () => Object.assign(new Error('HTTP 409'), {
      statusCode: 409, data: { error: { code: 'CMS_009' } },
    })

    it('AC-15: 自動保存が 409 CMS_030 なら suspended を返し、競合として扱わない（通知しない・conflict は false）', async () => {
      const { autoSave, onConflict, state } = setup()
      state.adopt(okResponse(4))
      autoSave.mockRejectedValue(autoSaveRejected())

      expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('suspended')
      expect(onConflict).not.toHaveBeenCalled()
      expect(state.conflict.value).toBe(false)
      expect(state.version.value).toBe(4)
    })

    it('AC-15: CMS_030 の後も PUT はそのまま送れる（保持中の version で保存できる）', async () => {
      const { update, autoSave, onConflict, state } = setup()
      state.adopt(okResponse(4))
      autoSave.mockRejectedValue(autoSaveRejected())
      update.mockResolvedValue(okResponse(5))

      await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })
      expect(await state.save(10, { title: 't', body: 'b' })).toBe('ok')
      expect(update).toHaveBeenCalledWith(10, { title: 't', body: 'b', version: 4 })
      expect(onConflict).not.toHaveBeenCalled()
    })

    it('AC-15（回帰）: 自動保存が 409 CMS_009 なら従来どおり競合として通知し、conflict にする', async () => {
      const { autoSave, onConflict, state } = setup()
      state.adopt(okResponse(4))
      autoSave.mockRejectedValue(versionConflict())

      expect(await state.runAutoSave(10, { title: 't', body: 'b', excerpt: null })).toBe('conflict')
      expect(onConflict).toHaveBeenCalledTimes(1)
      expect(state.conflict.value).toBe(true)
    })
  })
})
