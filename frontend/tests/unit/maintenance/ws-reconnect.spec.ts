import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { reactive } from 'vue'
import { useChatWebSocket } from '~/composables/chat/useChatWebSocket'

/**
 * CMP-261224-2207: 完全メンテナンス中の BE は /ws を 503 にする。共有 STOMP クライアントの再接続が
 * 固定間隔のままだと全利用者の再試行が停止中の BE に集中するため、失敗が続く間は間隔を延ばす。
 * stompjs は本物を使い、WebSocket だけを差し替える。
 */
const auth = vi.hoisted(() => ({
  store: { user: { id: 7 }, isAuthenticated: true, accessToken: 'token', loadFromStorage: () => {} },
}))
mockNuxtImport('useAuthStore', () => () => auth.store)

// 利用者の切替を監視できるようにする。
auth.store = reactive(auth.store)

/** 接続を試みた時刻。 */
const attempts: number[] = []
let server: 'down' | 'up' = 'down'
const sockets: FakeSocket[] = []

class FakeSocket {
  binaryType = 'arraybuffer'
  readyState = 0
  url = 'ws://test/ws/websocket'
  onopen: (() => void) | null = null
  onmessage: ((event: { data: string }) => void) | null = null
  onclose: ((event: { code: number }) => void) | null = null
  onerror: (() => void) | null = null

  constructor() {
    attempts.push(Date.now())
    sockets.push(this)
    setTimeout(() => {
      if (server === 'down') this.drop()
      else {
        this.readyState = 1
        this.onopen?.()
      }
    }, 10)
  }

  send(data: string): void {
    if (String(data).startsWith('CONNECT'))
      setTimeout(() => this.onmessage?.({ data: 'CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0' }), 10)
  }

  drop(): void {
    this.readyState = 3
    this.onclose?.({ code: 1006 })
  }

  close(): void {
    this.drop()
  }
}

describe('共有 STOMP の再接続間隔', () => {
  beforeAll(() => {
    vi.useFakeTimers()
    vi.stubGlobal('WebSocket', FakeSocket)
    vi.spyOn(Math, 'random').mockReturnValue(0.999)
  })
  afterAll(() => {
    vi.unstubAllGlobals()
    vi.useRealTimers()
  })

  const gaps = () => attempts.slice(1).map((at, i) => at - attempts[i]!)

  it('接続に失敗し続ける間は間隔を延ばし（上限30秒・ゆらぎ付き）、復旧後は自動で繋ぎ直し、通常の切断は約1秒で戻る', async () => {
    const socket = useChatWebSocket()
    socket.subscribeRaw('/user/queue/test', () => {})

    await vi.advanceTimersByTimeAsync(120_000)
    expect(attempts.length).toBeLessThanOrEqual(12)
    expect(gaps()[0]).toBeLessThanOrEqual(1_100)
    expect(Math.max(...gaps())).toBeGreaterThan(20_000)
    expect(Math.max(...gaps())).toBeLessThanOrEqual(30_100)
    expect(socket.wsConnectionFailed.value).toBe(true)

    // ゆらぎ: 乱数が小さければ同じ段でも早く試みる
    vi.spyOn(Math, 'random').mockReturnValue(0)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(Math.min(...gaps().slice(-2))).toBeLessThan(16_000)

    server = 'up'
    await vi.advanceTimersByTimeAsync(31_000)
    expect(sockets.at(-1)!.readyState).toBe(1)
    expect(socket.wsConnectionFailed.value).toBe(false)

    // 復旧後の通常の切断は、延びた間隔を持ち越さない
    const before = attempts.length
    sockets.at(-1)!.drop()
    await vi.advanceTimersByTimeAsync(1_100)
    expect(attempts.length).toBe(before + 1)
    expect(sockets.at(-1)!.readyState).toBe(1)
  })

  /** 次の接続の試みが、延びた間隔の待ちに入るまで進める。 */
  async function failUntilWaiting() {
    server = 'down'
    sockets.at(-1)!.drop()
    await vi.advanceTimersByTimeAsync(60_000)
    const last = attempts.length
    while (attempts.length === last) await vi.advanceTimersByTimeAsync(100)
    await vi.advanceTimersByTimeAsync(2_000)
  }

  it('延びた間隔の待ちの間にタブへ戻ったら、待たずに繋ぎ直す', async () => {
    await failUntilWaiting()
    server = 'up'
    const before = attempts.length
    document.dispatchEvent(new Event('visibilitychange'))
    await vi.advanceTimersByTimeAsync(1_100)
    expect(attempts.length).toBe(before + 1)
    expect(sockets.at(-1)!.readyState).toBe(1)
  })

  it('延びた間隔の待ちの間に利用者が切り替わったら、次の利用者は待たずに繋がる', async () => {
    await failUntilWaiting()
    server = 'up'
    const before = attempts.length
    auth.store.user = { id: 8 }
    useChatWebSocket().subscribeRaw('/user/queue/test', () => {})
    await vi.advanceTimersByTimeAsync(1_100)
    expect(attempts.length).toBeGreaterThan(before)
    expect(sockets.at(-1)!.readyState).toBe(1)
  })
})
