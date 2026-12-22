import { describe, expect, it, vi } from 'vitest'
import { useDetailReloadLock } from './detailReloadLock'
import type { DetailReloadResult } from './detailReloadLock'

/** CMP-261010-1127 検分 中②: ロックは「自分の要求が ok」ではなく、シェルの最新取得の結果に連動して解除される。 */
function lockWith(results: DetailReloadResult[]) {
  const queue = [...results]
  const reload = vi.fn(async () => queue.shift() ?? 'ok')
  return { lock: useDetailReloadLock(reload), reload }
}

describe('useDetailReloadLock', () => {
  it('ok で解除、failed・stale では解除しない', async () => {
    const failed = lockWith(['failed'])
    await failed.lock.reloadAfter('saved')
    expect(failed.lock.locked.value).toBe(true)
    expect(failed.lock.showFailure.value).toBe(true)

    const stale = lockWith(['stale'])
    await stale.lock.reloadAfter('saved')
    expect(stale.lock.locked.value).toBe(true)

    const ok = lockWith(['ok'])
    await ok.lock.reloadAfter('saved')
    expect(ok.lock.locked.value).toBe(false)
    expect(ok.lock.showFailure.value).toBe(false)
  })

  it('A が stale でも、後発の最新取得が ok と知らされれば解除され、失敗の案内も消える', async () => {
    const { lock } = lockWith(['stale'])
    await lock.reloadAfter('saved')
    expect(lock.showFailure.value).toBe(true)
    lock.noteFetchResult('ok')
    expect(lock.locked.value).toBe(false)
    expect(lock.showFailure.value).toBe(false)
  })

  it('後発が failed なら維持する', async () => {
    const { lock } = lockWith(['stale'])
    await lock.reloadAfter('conflict')
    lock.noteFetchResult('failed')
    expect(lock.locked.value).toBe(true)
    expect(lock.reason.value).toBe('conflict')
  })

  it('保存していない（unconfirmed でない）ときの ok は何もしない。denied は解除しない', async () => {
    const { lock } = lockWith(['denied'])
    lock.noteFetchResult('ok')
    expect(lock.locked.value).toBe(false)
    await lock.reloadAfter('saved')
    lock.noteFetchResult('denied')
    expect(lock.locked.value).toBe(true)
  })

  it('reset はスコープが変わったときの解除', async () => {
    const { lock } = lockWith(['failed'])
    await lock.reloadAfter('saved')
    lock.reset()
    expect(lock.locked.value).toBe(false)
  })

  it('再試行は同じ理由で取り直す。例外を投げられても止めたままにする', async () => {
    const reload = vi.fn<() => Promise<DetailReloadResult>>().mockRejectedValueOnce(new Error('x')).mockResolvedValueOnce('ok')
    const lock = useDetailReloadLock(reload)
    await expect(lock.reloadAfter('conflict')).resolves.toBe('failed')
    expect(lock.locked.value).toBe(true)
    await lock.retry()
    expect(lock.locked.value).toBe(false)
  })
})
