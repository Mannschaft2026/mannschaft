import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, it, expect, vi } from 'vitest'
import {
  decideGate,
  matchGateKey,
  matchesExtendedScopeClosure,
  type ClosureState,
} from '~/constants/featureGates'
import { EXTENDED_SCOPE_CLOSED_ROUTES } from '~/constants/extendedScopeRoutes.generated'

/**
 * 先行リリース A4-1 T4（CMP-261201-2347）: 範囲外ルートの閉鎖の判定純関数（試練・red 先行）。
 *
 * AC-7  閉鎖表／機能別キー／両方（AND 4 通り）／どちらでもない（ストア非接触）／SSR／未ログイン／unknown→ensure-closure
 * AC-8  scope-in-routes.txt の全件は閉でも pass（正本全件走査）
 * AC-9  判定はパスだけで決まり、ログイン状態・ロール・slug の実在に左右されない
 * AC-12 開では機能別キー OFF は従来の deny、両方 ON は pass
 */

/** 評価してはならない場面で呼ばれたら落とす enabled。 */
const mustNotEvaluate = (): boolean => {
  throw new Error('この経路では機能別キーを評価してはならない')
}

/** 正本の txt からパターンを読む（# 以降はコメント、空行は無視）。 */
function readRoutePatterns(fileName: string): string[] {
  const file = resolve(__dirname, '../../../../docs/features/early_release', fileName)
  return readFileSync(file, 'utf8')
    .split('\n')
    .map((line) => line.replace(/#.*$/, '').trim())
    .filter((line) => line.length > 0)
}

/**
 * パターンを実際に開かれうる具体パスへ直す。
 * `*` は閉鎖表の「具体値の閉鎖」（/features/shift など）に当たらない値に、`**` は 2 セグメントに置く。
 */
function toConcretePath(pattern: string): string {
  return pattern.replace(/\*\*/g, 'any/rest').replace(/\*/g, 'sample-x9')
}

const CLOSED_AND_GATED = '/teams/my-team/shifts'
const CLOSED_ONLY = '/pricing'
const GATED_ONLY = '/families'
const NEITHER = '/dashboard'

describe('matchesExtendedScopeClosure', () => {
  it('生成定数が空でなく、* は 1 セグメントとして前置き一致する', () => {
    expect(EXTENDED_SCOPE_CLOSED_ROUTES.length).toBeGreaterThan(0)
    expect(matchesExtendedScopeClosure('/pricing')).toBe(true)
    expect(matchesExtendedScopeClosure('/pricing/')).toBe(true)
    expect(matchesExtendedScopeClosure('/teams/my-team/shifts')).toBe(true)
    expect(matchesExtendedScopeClosure('/teams/my-team/shifts/12/board')).toBe(true)
    expect(matchesExtendedScopeClosure('/features/shift')).toBe(true)
  })

  it('範囲内・隣接名は巻き込まない', () => {
    expect(matchesExtendedScopeClosure('/')).toBe(false)
    expect(matchesExtendedScopeClosure('/dashboard')).toBe(false)
    expect(matchesExtendedScopeClosure('/teams/my-team')).toBe(false)
    expect(matchesExtendedScopeClosure('/features/schedule')).toBe(false)
    expect(matchesExtendedScopeClosure('/pricing-plans')).toBe(false)
    expect(matchesExtendedScopeClosure('/families')).toBe(false)
  })

  it('テストで使う代表パスの前提（閉鎖表と機能別キーの重なり）', () => {
    expect([matchesExtendedScopeClosure(CLOSED_AND_GATED), matchGateKey(CLOSED_AND_GATED)]).toEqual(
      [true, 'FEATURE_SHIFT_ENABLED'],
    )
    expect([matchesExtendedScopeClosure(CLOSED_ONLY), matchGateKey(CLOSED_ONLY)]).toEqual([
      true,
      null,
    ])
    expect([matchesExtendedScopeClosure(GATED_ONLY), matchGateKey(GATED_ONLY)]).toEqual([
      false,
      'FEATURE_FAMILY_CARE_ENABLED',
    ])
    expect([matchesExtendedScopeClosure(NEITHER), matchGateKey(NEITHER)]).toEqual([false, null])
  })
})

describe('(AC-7) decideGate の閉鎖入力', () => {
  const base = { isServer: false, isAuthenticated: true, publicLoaded: true }

  it('どちらにも当たらないパスは閉鎖状態・機能別キーとも見ずに pass（ストア非接触）', () => {
    for (const closure of ['open', 'closed', 'unknown'] as ClosureState[]) {
      const enabled = vi.fn(mustNotEvaluate)
      expect(decideGate({ ...base, path: NEITHER, closure, enabled })).toEqual({ action: 'pass' })
      expect(enabled).not.toHaveBeenCalled()
    }
  })

  it.each([
    // [path, 閉鎖キー, 機能別キー, 期待]
    [CLOSED_AND_GATED, 'open', true, { action: 'pass' }],
    [CLOSED_AND_GATED, 'open', false, { action: 'deny', gateKey: 'FEATURE_SHIFT_ENABLED' }],
    [CLOSED_AND_GATED, 'closed', true, { action: 'deny-closed' }],
    [CLOSED_AND_GATED, 'closed', false, { action: 'deny-closed' }],
  ] as const)(
    '両方に当たる %s: 閉鎖=%s・機能別=%s → AND 評価',
    (path, closure, featureOn, expected) => {
      expect(decideGate({ ...base, path, closure, enabled: () => featureOn })).toEqual(expected)
    },
  )

  it('閉鎖表だけに当たるパスは閉鎖キーだけで決まる', () => {
    expect(
      decideGate({ ...base, path: CLOSED_ONLY, closure: 'open', enabled: mustNotEvaluate }),
    ).toEqual({ action: 'pass' })
    expect(
      decideGate({ ...base, path: CLOSED_ONLY, closure: 'closed', enabled: mustNotEvaluate }),
    ).toEqual({ action: 'deny-closed' })
  })

  it('機能別キーだけに当たるパスは閉鎖状態を見ない（unknown でも ensure-closure にしない）', () => {
    expect(
      decideGate({ ...base, path: GATED_ONLY, closure: 'unknown', enabled: () => true }),
    ).toEqual({ action: 'pass' })
    expect(
      decideGate({ ...base, path: GATED_ONLY, closure: 'unknown', enabled: () => false }),
    ).toEqual({ action: 'deny', gateKey: 'FEATURE_FAMILY_CARE_ENABLED' })
  })

  it('閉鎖表に当たり閉鎖状態が未取得なら ensure-closure（SSR・未ログインでも同じ）', () => {
    for (const isServer of [true, false]) {
      for (const isAuthenticated of [true, false]) {
        expect(
          decideGate({
            path: CLOSED_ONLY,
            closure: 'unknown',
            isServer,
            isAuthenticated,
            publicLoaded: false,
            enabled: mustNotEvaluate,
          }),
        ).toEqual({ action: 'ensure-closure' })
        expect(
          decideGate({
            path: CLOSED_AND_GATED,
            closure: 'unknown',
            isServer,
            isAuthenticated,
            publicLoaded: false,
            enabled: mustNotEvaluate,
          }),
        ).toEqual({ action: 'ensure-closure' })
      }
    }
  })

  it('閉では SSR・未ログインでも deny-closed（機能別キーは評価しない）', () => {
    for (const isServer of [true, false]) {
      for (const isAuthenticated of [true, false]) {
        expect(
          decideGate({
            path: CLOSED_AND_GATED,
            closure: 'closed',
            isServer,
            isAuthenticated,
            publicLoaded: false,
            enabled: mustNotEvaluate,
          }),
        ).toEqual({ action: 'deny-closed' })
      }
    }
  })

  it('開なら機能別キーの判定は従来どおり（SSR は ssr-defer、未ログインは pass、未取得は ensure）', () => {
    expect(
      decideGate({
        path: CLOSED_AND_GATED,
        closure: 'open',
        isServer: true,
        isAuthenticated: true,
        publicLoaded: false,
        enabled: mustNotEvaluate,
      }),
    ).toEqual({ action: 'ssr-defer' })
    expect(
      decideGate({
        path: CLOSED_AND_GATED,
        closure: 'open',
        isServer: false,
        isAuthenticated: false,
        publicLoaded: false,
        enabled: mustNotEvaluate,
      }),
    ).toEqual({ action: 'pass' })
    expect(
      decideGate({
        path: CLOSED_AND_GATED,
        closure: 'open',
        isServer: false,
        isAuthenticated: true,
        publicLoaded: false,
        enabled: mustNotEvaluate,
      }),
    ).toEqual({ action: 'ensure' })
  })
})

describe('(AC-8) 範囲内ルートは閉でも pass', () => {
  const scopeIn = readRoutePatterns('scope-in-routes.txt')

  it('正本 scope-in-routes.txt を読めている', () => {
    expect(scopeIn.length).toBeGreaterThan(100)
  })

  it('全件が閉鎖表に当たらず、閉でも deny-closed にならない', () => {
    const offenders = scopeIn.filter((pattern) => {
      const path = toConcretePath(pattern)
      if (matchesExtendedScopeClosure(path)) return true
      const decision = decideGate({
        path,
        closure: 'closed',
        isServer: false,
        isAuthenticated: true,
        publicLoaded: true,
        enabled: () => true,
      })
      return decision.action !== 'pass'
    })
    expect(offenders).toEqual([])
  })

  it('閉鎖表（生成定数）は正本 scope-out-routes.txt と一致し、全件が閉で deny-closed', () => {
    const scopeOut = readRoutePatterns('scope-out-routes.txt')
    expect([...EXTENDED_SCOPE_CLOSED_ROUTES]).toEqual(scopeOut)
    const notClosed = scopeOut.filter(
      (pattern) =>
        decideGate({
          path: toConcretePath(pattern),
          closure: 'closed',
          isServer: false,
          isAuthenticated: false,
          publicLoaded: false,
          enabled: mustNotEvaluate,
        }).action !== 'deny-closed',
    )
    expect(notClosed).toEqual([])
  })
})

describe('大文字小文字を変えた直打ち（vue-router は区別しない）', () => {
  it.each([
    '/PRICING',
    '/Pricing',
    '/Features/shift',
    '/teams/x/Shifts',
    '/Teams/My-Team/SHIFTS/12/board',
  ])('%s も閉鎖表に当たり、閉で deny-closed', (path) => {
    expect(matchesExtendedScopeClosure(path)).toBe(true)
    expect(
      decideGate({
        path,
        closure: 'closed',
        isServer: false,
        isAuthenticated: true,
        publicLoaded: true,
        enabled: () => true,
      }),
    ).toEqual({ action: 'deny-closed' })
  })

  it('機能別キーの照合も大文字小文字を区別しない', () => {
    expect(matchGateKey('/SHIFT/1')).toBe('FEATURE_SHIFT_ENABLED')
    expect(matchGateKey('/Families')).toBe('FEATURE_FAMILY_CARE_ENABLED')
    expect(
      decideGate({
        path: '/Families',
        closure: 'unknown',
        isServer: false,
        isAuthenticated: true,
        publicLoaded: true,
        enabled: () => false,
      }),
    ).toEqual({ action: 'deny', gateKey: 'FEATURE_FAMILY_CARE_ENABLED' })
  })
})

describe('(AC-9) 閉鎖はパスだけで決まりロール・slug に左右されない', () => {
  it.each([
    ['自チーム', '/teams/my-team/shifts'],
    ['他テナントのチーム', '/teams/other-tenant-team/shifts'],
    ['存在しない slug', '/teams/no-such-team-zzz/shifts'],
  ])('%s（%s）は未ログイン・ログイン済みで同一の deny-closed', (_label, path) => {
    const results = [true, false].map((isAuthenticated) =>
      decideGate({
        path,
        closure: 'closed',
        isServer: false,
        isAuthenticated,
        publicLoaded: true,
        enabled: () => true,
      }),
    )
    expect(results).toEqual([{ action: 'deny-closed' }, { action: 'deny-closed' }])
  })
})
