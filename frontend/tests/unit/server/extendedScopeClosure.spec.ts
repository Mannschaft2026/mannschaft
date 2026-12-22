import { describe, it, expect, vi } from 'vitest'
import {
  closureStateFromFlags,
  createClosureStateReader,
  decideClosureContext,
  isExtendedScopeClosurePageRequest,
  isPageRequest,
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

/**
 * 先行リリース A4-2（CMP-261201-2347）検分指摘 1: 範囲内ページの SSR を閉鎖状態の取得で待たせない。
 * Nitro の middleware がページ要求ごとに閉鎖状態を `event.context` に置き、Vue 側の起動時プラグインはそれを読む（二重取得しない）。
 * 範囲内ページは最後に取れた値を待たずに使い（古ければ裏で取り直す）、一度も取れていない・直近が失敗なら unknown（導線は隠す）。
 */
describe('isPageRequest', () => {
  it('GET/HEAD のページ要求だけ（API・内部・静的資産・更新系は除く）', () => {
    expect(isPageRequest('GET', '/dashboard')).toBe(true)
    expect(isPageRequest('HEAD', '/')).toBe(true)
    expect(isPageRequest('GET', '/jobs')).toBe(true)
    expect(isPageRequest('GET', '/api/v1/jobs')).toBe(false)
    expect(isPageRequest('GET', '/_nuxt/entry.js')).toBe(false)
    expect(isPageRequest('GET', '/favicon.ico')).toBe(false)
    expect(isPageRequest('POST', '/dashboard')).toBe(false)
  })
})

describe('createClosureStateReader().peek', () => {
  const closed = [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }]
  const open = [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: true }]

  it('一度も取れていなければ unknown を返し、待たずに裏で取得を始める', async () => {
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
    expect(read.peek()).toBe('unknown')
    expect(fetchFlags).toHaveBeenCalledTimes(1)
    resolve!(closed)
    await Promise.resolve()
    await Promise.resolve()
    expect(read.peek()).toBe('closed')
    expect(fetchFlags).toHaveBeenCalledTimes(1)
  })

  it('TTL を過ぎても最後に取れた値を待たずに返し、裏で取り直す', async () => {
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
    expect(read.peek()).toBe('closed')
    expect(fetchFlags).toHaveBeenCalledTimes(1)
    now = 6_000
    expect(read.peek()).toBe('closed')
    expect(fetchFlags).toHaveBeenCalledTimes(2)
    await vi.waitFor(() => expect(read.peek()).toBe('open'))
  })

  it('直近の取得が失敗したら unknown（fail-closed。古い値を使い続けない）', async () => {
    let now = 0
    const logFailure = vi.fn()
    const fetchFlags = vi
      .fn()
      .mockResolvedValueOnce(open)
      .mockRejectedValueOnce(new Error('ECONNREFUSED'))
    const read = createClosureStateReader({ fetchFlags, now: () => now, ttlMs: 5_000, logFailure })
    expect(await read()).toBe('open')
    now = 6_000
    expect(await read()).toBe('unknown')
    expect(read.peek()).toBe('unknown')
    expect(logFailure).toHaveBeenCalledTimes(1)
  })
})

describe('decideClosureContext', () => {
  const closed = [{ flagKey: 'FEATURE_EXTENDED_SCOPE_ENABLED', enabled: false }]

  it('ページ要求でなければ何もしない（取得しない）', async () => {
    const fetchFlags = vi.fn().mockResolvedValue(closed)
    const read = createClosureStateReader({
      fetchFlags,
      now: () => 0,
      ttlMs: 5_000,
      logFailure: vi.fn(),
    })
    expect(await decideClosureContext('GET', '/api/v1/x', read)).toBeNull()
    expect(fetchFlags).not.toHaveBeenCalled()
  })

  it('範囲内ページは取得を待たない（未取得なら unknown を置き、拒否しない）', async () => {
    const fetchFlags = vi.fn(() => new Promise<typeof closed>(() => {}))
    const read = createClosureStateReader({
      fetchFlags,
      now: () => 0,
      ttlMs: 5_000,
      logFailure: vi.fn(),
    })
    expect(await decideClosureContext('GET', '/dashboard', read)).toEqual({
      state: 'unknown',
      deny: false,
    })
  })

  it('閉鎖表に当たるページは取得を待ち、閉なら拒否する', async () => {
    const fetchFlags = vi.fn().mockResolvedValue(closed)
    const read = createClosureStateReader({
      fetchFlags,
      now: () => 0,
      ttlMs: 5_000,
      logFailure: vi.fn(),
    })
    expect(await decideClosureContext('GET', '/jobs', read)).toEqual({
      state: 'closed',
      deny: true,
    })
    // 同じ値を使い回す範囲内ページは閉の値を待たずに得る。
    expect(await decideClosureContext('GET', '/dashboard', read)).toEqual({
      state: 'closed',
      deny: false,
    })
    expect(fetchFlags).toHaveBeenCalledTimes(1)
  })
})
