import { describe, it, expect, beforeEach, vi } from 'vitest'
import { ref, reactive } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'

/**
 * CMP-261201-2347 A4-4: 初期 HTTP スナップショットが 403 + FEATURE_GATE_001（機能の閉鎖）のとき、
 * 一瞬 OFFLINE を挟まず即 CLOSED にし、STOMP も張らない（試合観戦・緊急休診 共通）。
 * 他の失敗（通信断・権限拒否の 403）は従来どおり OFFLINE。
 */
const h = vi.hoisted(() => ({
  instances: [] as unknown[],
  failure: null as unknown,
  authStore: {
    accessToken: null as string | null,
    isAuthenticated: true,
    user: { id: 7 } as { id: number } | null,
    loadFromStorage: () => {},
  },
}))

vi.mock('@stomp/stompjs', () => {
  class MockClient {
    connected = false
    active = false
    connectHeaders = {}
    subscribe = vi.fn(() => ({ id: 's', unsubscribe: vi.fn() }))
    deactivate = vi.fn(async () => {})
    activate = vi.fn()
    constructor() {
      h.instances.push(this)
    }
  }
  return { Client: MockClient }
})

h.authStore = reactive(h.authStore)
mockNuxtImport('useAuthStore', () => () => h.authStore)
mockNuxtImport('useEmergencyClosureApi', () => () => ({
  getConfirmations: vi.fn(async () => {
    throw h.failure
  }),
}))
mockNuxtImport('useMatchApi', () => () => ({
  getMatch: vi.fn(async () => {
    throw h.failure
  }),
}))
mockNuxtImport('useMatchEventApi', () => () => ({
  listEvents: vi.fn().mockResolvedValue({ events: [] }),
}))

const closedError = { statusCode: 403, data: { error: { code: 'FEATURE_GATE_001' } } }
const forbiddenError = { statusCode: 403, data: { error: { code: 'COMMON_002' } } }

async function create(kind: 'emergency' | 'match') {
  vi.resetModules()
  if (kind === 'emergency') {
    const m = await import('~/composables/useEmergencyClosureLive')
    return m.useEmergencyClosureLive({ teamId: ref(42), apiTeamRef: ref('42'), closureId: 100 })
  }
  const m = await import('~/composables/match/useMatchLiveSpectator')
  return m.useMatchLiveSpectator({ orgId: ref(1), teamId: ref(2), matchId: 'm-1' })
}

beforeEach(() => {
  h.instances.length = 0
})

describe.each(['emergency', 'match'] as const)('%s — スナップショット 403 の扱い', (kind) => {
  it('FEATURE_GATE_001 は即 CLOSED（OFFLINE を挟まず、STOMP も張らない）', async () => {
    h.failure = closedError
    const live = await create(kind)
    await live.start()
    expect(live.connectionState.value).toBe('CLOSED')
    expect(h.instances).toHaveLength(0)
  })

  it('権限拒否の 403 は従来どおり OFFLINE（CLOSED にしない）', async () => {
    h.failure = forbiddenError
    const live = await create(kind)
    await live.start()
    expect(live.connectionState.value).toBe('OFFLINE')
  })
})
