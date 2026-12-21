import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { startJobCheckInFlush } from '~/plugins/jobCheckInOnlineFlush.client'
import {
  __resetDexieAvailabilityForTest,
  useOfflineCheckInQueue,
  type QueuedCheckInPayload,
} from '~/composables/jobs/useOfflineCheckInQueue'

/**
 * 先行リリース A4-5 T8（CMP-261201-2347）: 求人チェックインのオフライン待ち行列の送信（AC-1h・P2-11）。
 * 求人（jobmatching）は範囲外。閉鎖中・未取得・取得失敗では、起動時・再接続時・開放確定時のどの経路でも
 * `POST /api/v1/jobs/check-ins` を 1 回も送らず、保存済みの項目は変えない。開放が確定したらオンラインのときだけ再送する。
 * 実際の待ち行列（fake-indexeddb 上の Dexie）を使い、送信は `useApi` のモックの呼び出し回数で数える。
 */
const h = vi.hoisted(() => ({ post: vi.fn() }))
mockNuxtImport('useApi', () => () => h.post)

function payload(token: string): QueuedCheckInPayload {
  return {
    contractId: 4001,
    token,
    shortCode: null,
    type: 'IN',
    scannedAt: '2026-12-17T01:00:00.000Z',
    clientUserAgent: 'ua/1.0',
  }
}

async function seed(...tokens: string[]): Promise<void> {
  const queue = useOfflineCheckInQueue()
  for (const t of tokens) await queue.enqueue(payload(t))
}

async function pendingTokens(): Promise<string[]> {
  const items = await useOfflineCheckInQueue().getPending()
  return items.map((i) => String(i.body.token)).sort()
}

function sentTokens(): string[] {
  return h.post.mock.calls.map((c) => String((c[1] as { body: { token: string } }).body.token))
}

function setup(opts: { open: boolean; online?: boolean; unknown?: boolean; load?: () => Promise<void> }) {
  const open = ref(opts.open)
  const unknown = ref(opts.unknown ?? false)
  const win = new EventTarget() as unknown as Pick<Window, 'addEventListener'> & EventTarget
  let online = opts.online ?? true
  const load = vi.fn(opts.load ?? (async () => {}))
  const flush = startJobCheckInFlush({
    isOpen: open,
    win,
    isOnline: () => online,
    isClosureUnknown: () => unknown.value,
    loadClosureState: load,
  })
  return {
    open,
    unknown,
    load,
    flush,
    reconnect: async () => {
      online = true
      win.dispatchEvent(new Event('online'))
      await flush.whenIdle()
    },
    setOnline: (v: boolean) => {
      online = v
    },
  }
}

beforeEach(async () => {
  __resetDexieAvailabilityForTest()
  await useOfflineCheckInQueue().clearAll()
  h.post.mockReset().mockResolvedValue({ data: { id: 1 } })
})
afterEach(async () => {
  await useOfflineCheckInQueue().clearAll()
})

describe('求人チェックインの待ち行列: 閉鎖・未取得・取得失敗（open=false）で送信 0（AC-1h）', () => {
  it('起動時（オンライン）に 3 件残っていても送信 0 件で、保存済みの項目は変わらない', async () => {
    await seed('a', 'b', 'c')
    const { flush } = setup({ open: false })
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(0)
    expect(await pendingTokens()).toEqual(['a', 'b', 'c'])
  })

  it('再接続（online イベント）でも送信 0 件で、保存済みの項目は変わらない', async () => {
    await seed('a', 'b', 'c')
    const { reconnect } = setup({ open: false, online: false })
    await reconnect()
    expect(h.post).toHaveBeenCalledTimes(0)
    expect(await pendingTokens()).toEqual(['a', 'b', 'c'])
  })

  it('閉鎖のまま起動→再接続を繰り返しても送信 0 件', async () => {
    await seed('a')
    const { flush, reconnect } = setup({ open: false })
    await flush.whenIdle()
    await reconnect()
    await reconnect()
    expect(h.post).toHaveBeenCalledTimes(0)
    expect(await pendingTokens()).toEqual(['a'])
  })
})

describe('求人チェックインの待ち行列: 開放が確定したら再送する（AC-1h・AC-1k）', () => {
  it('未取得→開放が確定した時点で、オンラインなら 3 件を順に 1 回ずつ送って空にする', async () => {
    await seed('a', 'b', 'c')
    const { open, flush } = setup({ open: false })
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(0)
    open.value = true
    await vi.waitFor(() => expect(h.post).toHaveBeenCalledTimes(3))
    await flush.whenIdle()
    expect(sentTokens().sort()).toEqual(['a', 'b', 'c'])
    expect(await pendingTokens()).toEqual([])
  })

  it('未取得→開放が確定してもオフラインなら送らない。再接続で初めて送る', async () => {
    await seed('a')
    const { open, flush, reconnect } = setup({ open: false, online: false })
    open.value = true
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(0)
    await reconnect()
    expect(h.post).toHaveBeenCalledTimes(1)
    expect(await pendingTokens()).toEqual([])
  })

  it('未取得→閉鎖が確定したら 0 件のまま', async () => {
    await seed('a')
    const { open, flush } = setup({ open: false })
    open.value = false
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(0)
    expect(await pendingTokens()).toEqual(['a'])
  })

  it('開放中の起動では従来どおり起動時に 1 回送る（対照）', async () => {
    await seed('a')
    const { flush } = setup({ open: true })
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(1)
    expect(await pendingTokens()).toEqual([])
  })

  it('送信の途中で閉鎖に変わったら、残りを送らず保持する', async () => {
    await seed('a', 'b', 'c')
    const ctl = setup({ open: false })
    h.post.mockImplementation(async () => {
      ctl.open.value = false
      return { data: { id: 1 } }
    })
    ctl.open.value = true
    await vi.waitFor(() => expect(h.post).toHaveBeenCalled())
    await ctl.flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(1)
    expect((await pendingTokens()).length).toBe(2)
  })
})

describe('求人チェックインの待ち行列: 途中失敗と重複（AC-1h）', () => {
  it('3 件中 2 件目が失敗したら 1 件目だけを削除し、残りは保持する', async () => {
    await seed('a', 'b', 'c')
    h.post
      .mockResolvedValueOnce({ data: { id: 1 } })
      .mockRejectedValueOnce(new Error('boom'))
    const { flush } = setup({ open: true })
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(2)
    expect(await pendingTokens()).toEqual(['b', 'c'])
  })

  it('起動・再接続・開放確定が重なっても、同じ項目を二重に送らない', async () => {
    await seed('a', 'b')
    const { open, flush, reconnect } = setup({ open: false })
    open.value = true
    await Promise.all([reconnect(), reconnect(), flush.whenIdle()])
    await flush.whenIdle()
    expect(sentTokens().sort()).toEqual(['a', 'b'])
  })
})

describe('求人チェックインの待ち行列: 0 件（P2-11）', () => {
  it.each([
    ['閉鎖（open=false）', false],
    ['開放（open=true）', true],
  ])('%s: 待ち行列 0 件なら起動・再接続・状態遷移のどの経路でも送信 0 件', async (_label, openState) => {
    const { open, flush, reconnect } = setup({ open: openState })
    await flush.whenIdle()
    await reconnect()
    open.value = !openState
    await flush.whenIdle()
    open.value = openState
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(0)
  })

  it('0 件→あり: 閉鎖中に 1 件積まれても送らず、開放が確定したら 1 回だけ送る', async () => {
    const { open, flush, reconnect } = setup({ open: false })
    await flush.whenIdle()
    await seed('a')
    await reconnect()
    expect(h.post).toHaveBeenCalledTimes(0)
    open.value = true
    await vi.waitFor(() => expect(h.post).toHaveBeenCalledTimes(1))
    await flush.whenIdle()
    expect(await pendingTokens()).toEqual([])
  })

  it('0 件→あり: 開放中で起動時 0 件でも、後から積まれた分は再接続で送る', async () => {
    const { flush, reconnect } = setup({ open: true })
    await flush.whenIdle()
    expect(h.post).toHaveBeenCalledTimes(0)
    await seed('a')
    await reconnect()
    expect(h.post).toHaveBeenCalledTimes(1)
  })
})

describe('求人チェックインの待ち行列: 閉鎖状態が未取得・失敗のままの再接続（検分 P2）', () => {
  it('再接続時に未取得なら閉鎖状態を 1 回取り直し、開放が確認できたときだけ再送する', async () => {
    await seed('a', 'b')
    const ctl = setup({ open: false, online: false, unknown: true })
    ctl.load.mockImplementation(async () => {
      ctl.unknown.value = false
      ctl.open.value = true
    })
    await ctl.reconnect()
    await vi.waitFor(() => expect(h.post).toHaveBeenCalledTimes(2))
    await ctl.flush.whenIdle()
    expect(ctl.load).toHaveBeenCalledTimes(1)
    expect(await pendingTokens()).toEqual([])
  })

  it('取り直しても閉鎖が確定、または取得に失敗したままなら送信 0 件で保持する', async () => {
    await seed('a')
    const ctl = setup({ open: false, online: false, unknown: true })
    ctl.load.mockRejectedValueOnce(new Error('offline'))
    await ctl.reconnect()
    expect(h.post).toHaveBeenCalledTimes(0)
    ctl.load.mockImplementation(async () => {
      ctl.unknown.value = false
    })
    await ctl.reconnect()
    expect(h.post).toHaveBeenCalledTimes(0)
    expect(await pendingTokens()).toEqual(['a'])
  })

  it('確定済み（開・閉）なら再接続で取り直さない', async () => {
    const ctl = setup({ open: false, online: false, unknown: false })
    await ctl.reconnect()
    expect(ctl.load).toHaveBeenCalledTimes(0)
  })
})
