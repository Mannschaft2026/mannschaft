import { describe, it, expect, vi } from 'vitest'
import {
  closureStateFromFlags,
  createClosureStateReader,
  isExtendedScopeClosurePageRequest,
} from '../../../server/utils/extendedScopeClosure'
import { buildGateRouteRules } from '~/constants/featureGates'

/**
 * 先行リリース A4-1（CMP-261201-2347）: サーバー middleware（server/middleware/extended-scope-closure.ts）の純関数部分。
 *
 * AC-10 `ssr: false`（GATE_ROUTE_MAP の静的プレフィクス）配下の閉鎖ページ（例 /jobs）も、ページ要求の段階で判定対象になる
 * 要修正2 大文字小文字を変えた直打ちもすり抜けない
 * AC-14 取得失敗は unknown（素通し）＋ログ。拒否にも開放にも誤変換しない
 */

describe('isExtendedScopeClosurePageRequest', () => {
  it('(AC-10) ssr:false 配下の閉鎖ページ /jobs も判定対象（SSR が動かない経路を Vue 側の middleware に頼らない）', () => {
    expect(buildGateRouteRules()['/jobs']).toEqual({ ssr: false })
    expect(isExtendedScopeClosurePageRequest('GET', '/jobs')).toBe(true)
    expect(isExtendedScopeClosurePageRequest('GET', '/jobs/123?tab=detail')).toBe(true)
    expect(isExtendedScopeClosurePageRequest('HEAD', '/market')).toBe(true)
  })

  it('SSR が動く閉鎖ページ・具体値の閉鎖も対象', () => {
    expect(isExtendedScopeClosurePageRequest('GET', '/pricing')).toBe(true)
    expect(isExtendedScopeClosurePageRequest('GET', '/features/shift')).toBe(true)
    expect(isExtendedScopeClosurePageRequest('GET', '/teams/my-team/shifts')).toBe(true)
  })

  it('(要修正2) 大文字小文字を変えても対象', () => {
    for (const path of ['/PRICING', '/Pricing', '/Features/shift', '/teams/x/Shifts', '/JOBS']) {
      expect(isExtendedScopeClosurePageRequest('GET', path), path).toBe(true)
    }
  })

  it('範囲内ページ・API・Nuxt 内部・静的資産・更新系は対象外', () => {
    expect(isExtendedScopeClosurePageRequest('GET', '/dashboard')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('GET', '/teams/my-team')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('GET', '/features/schedule')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('GET', '/api/v1/jobs')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('GET', '/_nuxt/jobs.js')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('GET', '/__nuxt_error?url=/pricing')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('GET', '/jobs/logo.png')).toBe(false)
    expect(isExtendedScopeClosurePageRequest('POST', '/jobs')).toBe(false)
  })
})

describe('closureStateFromFlags', () => {
  it('閉鎖キーの enabled で開閉。行が無い・応答が空なら閉（fail-closed）', () => {
    expect(
      closureStateFromFlags([{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }]),
    ).toBe('open')
    expect(
      closureStateFromFlags([{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }]),
    ).toBe('closed')
    expect(closureStateFromFlags([])).toBe('closed')
    expect(closureStateFromFlags(undefined)).toBe('closed')
  })
})

describe('createClosureStateReader', () => {
  const closed = [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }]
  const open = [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }]

  it('TTL の間は使い回し、過ぎたら取り直す（切り替えが数秒で反映される）', async () => {
    let now = 0
    const fetchFlags = vi.fn().mockResolvedValueOnce(closed).mockResolvedValueOnce(open)
    const read = createClosureStateReader({
      fetchFlags,
      now: () => now,
      ttlMs: 5_000,
      logFailure: vi.fn(),
    })

    expect(await read()).toBe('closed')
    now = 4_999
    expect(await read()).toBe('closed')
    expect(fetchFlags).toHaveBeenCalledTimes(1)
    now = 5_000
    expect(await read()).toBe('open')
    expect(fetchFlags).toHaveBeenCalledTimes(2)
  })

  it('同時の要求は 1 本に束ねる', async () => {
    let resolve: ((v: typeof closed) => void) | undefined
    const fetchFlags = vi.fn(
      () =>
        new Promise<typeof closed>((r) => {
          resolve = r
        }),
    )
    const read = createClosureStateReader({
      fetchFlags,
      now: () => 0,
      ttlMs: 5_000,
      logFailure: vi.fn(),
    })
    const all = Promise.all([read(), read(), read()])
    resolve!(closed)
    expect(await all).toEqual(['closed', 'closed', 'closed'])
    expect(fetchFlags).toHaveBeenCalledTimes(1)
  })

  it('(AC-14) 取得失敗は unknown（素通し）でログに残し、失敗は使い回さない', async () => {
    const logFailure = vi.fn()
    const fetchFlags = vi
      .fn()
      .mockRejectedValueOnce(new Error('ECONNREFUSED'))
      .mockResolvedValueOnce(closed)
    const read = createClosureStateReader({ fetchFlags, now: () => 0, ttlMs: 5_000, logFailure })

    expect(await read()).toBe('unknown')
    expect(logFailure).toHaveBeenCalledTimes(1)
    expect(await read()).toBe('closed')
  })
})
