/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 一覧の取り直しは「この呼び出しで反映できたか」を返す。画面が破棄されて応答を捨てた
 * 取り直しを成功と扱うと、古い一覧のまま照合して書き込みが送られる。
 */
import { effectScope } from 'vue'
import { beforeEach, describe, expect, it } from 'vitest'
import { usePermissionGroupList } from '~/composables/usePermissionGroupList'
import type { Viewed } from '~/composables/useExtendedScopeView'

type List = Viewed<{ data: number[] }>
let resolve!: (value: List) => void
let reject!: (error: Error) => void
let calls = 0
const fetcher = () => new Promise<List>((ok, ng) => {
  calls++
  resolve = ok
  reject = ng
})
function create(canLoad = () => true) {
  const scope = effectScope()
  const list = scope.run(() => usePermissionGroupList<number>(fetcher, canLoad, () => []))!
  return { scope, list }
}

beforeEach(() => {
  calls = 0
})

describe.each(['refresh', 'reloadSince', 'load'] as const)('%s の結果', (name) => {
  const start = (list: ReturnType<typeof create>['list']) => name === 'reloadSince' ? list.reloadSince(Number.MAX_SAFE_INTEGER) : list[name]()

  it('反映できたら applied', async () => {
    const { list } = create()
    const result = start(list)
    resolve({ view: null, data: { data: [1] } })
    expect(await result).toBe('applied')
    expect(list.groups.value).toEqual([1])
  })

  it('失敗したら failed', async () => {
    const { list } = create()
    const result = start(list)
    reject(new Error('boom'))
    expect(await result).toBe('failed')
  })

  it('途中で画面が破棄されたら discarded（反映しない）', async () => {
    const { scope, list } = create()
    const result = start(list)
    scope.stop()
    resolve({ view: null, data: { data: [1] } })
    expect(await result).toBe('discarded')
    expect(list.groups.value).toEqual([])
  })

  it('破棄の後に呼んでも取りに行かず discarded', async () => {
    const { scope, list } = create()
    scope.stop()
    expect(await start(list)).toBe('discarded')
    expect(calls).toBe(0)
  })

  it('取得できるスコープが無ければ discarded', async () => {
    const { list } = create(() => false)
    expect(await start(list)).toBe('discarded')
  })
})
