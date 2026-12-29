// @vitest-environment node
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useInboxStore } from '../../../app/stores/useInboxStore'

const { getInbox } = vi.hoisted(() => ({ getInbox: vi.fn() }))
vi.mock('~/composables/useInboxApi', () => ({ useInboxApi: () => ({ getInbox }) }))
const response = (items: object[], page = 0, hasMore = false) => ({ data: { items, page, hasMore, totalEstimated: items.length } })

describe('受信箱の一覧取得', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    getInbox.mockReset()
    vi.stubGlobal('useInboxApi', () => ({ getInbox }))
  })

  afterEach(() => vi.unstubAllGlobals())

  it.each([[401, 'generic'], [403, 'forbidden'], [404, 'notFoundOrForbidden'], [500, 'server']])('%i の取得失敗と成功後の解除', async (status, key) => {
    const store = useInboxStore()
    getInbox.mockRejectedValueOnce({ status }).mockResolvedValueOnce(response([]))
    await store.fetchInbox()
    expect(store.listError).toBe(key)
    expect(store.items).toEqual([])
    await store.fetchInbox()
    expect(store.listError).toBeNull()
    expect(store.items).toEqual([])
  })

  it('切替失敗時は以前の一覧を残さず古い応答も反映しない', async () => {
    const store = useInboxStore()
    let resolveOld!: (value: ReturnType<typeof response>) => void
    getInbox.mockResolvedValueOnce(response([{ id: 'old' }])).mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve })).mockRejectedValueOnce({ status: 500 })
    await store.fetchInbox()
    const old = store.switchTab('SNOOZED')
    await store.switchTab('ARCHIVED')
    resolveOld(response([{ id: 'stale' }]))
    await old
    expect(store.items).toEqual([])
    expect(store.listError).toBe('server')
    expect(store.loading).toBe(false)
  })

  it('追加取得に失敗しても一覧とページを保持し再試行する', async () => {
    const store = useInboxStore()
    getInbox.mockResolvedValueOnce(response([{ id: 'one' }], 0, true)).mockRejectedValueOnce({ status: 500 }).mockResolvedValueOnce(response([{ id: 'two' }], 1))
    await store.fetchInbox()
    await store.fetchMore()
    expect(store.moreError).toBe('server')
    expect(store.page).toBe(0)
    expect(store.items.map(item => item.id)).toEqual(['one'])
    await store.fetchMore()
    expect(store.moreError).toBeNull()
    expect(store.items.map(item => item.id)).toEqual(['one', 'two'])
  })
  it('追加取得の応答がフィルタ変更後に届いても新しい一覧を汚さない', async () => {
    const store = useInboxStore()
    let resolveMore!: (value: ReturnType<typeof response>) => void
    getInbox.mockResolvedValueOnce(response([{ id: 'one' }], 0, true))
      .mockImplementationOnce(() => new Promise(resolve => { resolveMore = resolve }))
      .mockResolvedValueOnce(response([]))
    await store.fetchInbox()
    const more = store.fetchMore()
    await store.setPriorityFilter(['URGENT'])
    resolveMore(response([{ id: 'stale' }], 1))
    await more
    expect(store.items).toEqual([])
    expect(store.moreError).toBeNull()
    expect(store.loading).toBe(false)
  })

})
