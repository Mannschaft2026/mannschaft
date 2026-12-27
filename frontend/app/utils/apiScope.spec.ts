import { describe, expect, it } from 'vitest'
import { buildApiScopeBase } from './apiScope'

describe('buildApiScopeBase', () => {
  it.each([
    ['team', '42', '/api/v1/teams/42'],
    ['organization', '42', '/api/v1/organizations/42'],
    ['team', '', '/api/v1/teams/'],
    ['organization', '0', '/api/v1/organizations/0'],
    ['team', 'my-team', '/api/v1/teams/my-team'],
    ['organization', '日 本/%?x=1', '/api/v1/organizations/日 本/%?x=1'],
  ] as const)('%sのID「%s」を無加工で連結する', (scopeType, scopeId, expected) => {
    expect(buildApiScopeBase(scopeType, scopeId)).toBe(expected)
  })
})
