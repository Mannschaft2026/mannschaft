// @vitest-environment node
import { afterEach, describe, expect, it, vi } from 'vitest'
import { buildApiQuery } from './apiQuery'
import { buildVillageApiQuery } from '../composables/village/villageQuery'
import { buildQuery } from '../composables/chat/chatQuery'
import { useSkillApi } from '../composables/useSkillApi'
import { useMatchingApi } from '../composables/useMatchingApi'
import { useVillageApi } from '../composables/village/useVillageApi'

const { mockApi } = vi.hoisted(() => ({ mockApi: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => mockApi }))

afterEach(() => vi.unstubAllGlobals())

describe('APIクエリの既存契約', () => {
  it('通常APIはnullishだけを省き順序とString変換を保つ', () => {
    const params = Object.freeze({
      nil: null,
      missing: undefined,
      zero: 0,
      flag: false,
      empty: '',
      term: '日本 &',
      list: ['a', 'b'],
    })
    expect(buildApiQuery(params)).toBe(
      'zero=0&flag=false&empty=&term=%E6%97%A5%E6%9C%AC+%26&list=a%2Cb',
    )
    expect(params).toEqual({
      nil: null,
      missing: undefined,
      zero: 0,
      flag: false,
      empty: '',
      term: '日本 &',
      list: ['a', 'b'],
    })
    expect(buildApiQuery({})).toBe('')
    expect(buildQuery(params)).toBe(buildApiQuery(params))
  })

  it('村APIは空文字も省き非空時だけ疑問符を付ける', () => {
    const params = Object.freeze({
      nil: null,
      missing: undefined,
      empty: '',
      zero: 0,
      flag: false,
      term: '日本 &',
    })
    expect(buildVillageApiQuery(params)).toBe('?zero=0&flag=false&term=%E6%97%A5%E6%9C%AC+%26')
    expect(params.empty).toBe('')
    for (const empty of [undefined, null, {}, { term: '' }])
      expect(buildVillageApiQuery(empty)).toBe('')
  })

  it('値のString変換失敗をそのまま伝搬する', () => {
    const failure = new Error('変換不可')
    const params = {
      value: {
        toString() {
          throw failure
        },
      },
    }
    expect(() => buildApiQuery(params)).toThrow(failure)
    expect(() => buildVillageApiQuery(params)).toThrow(failure)
  })

  it('完成URLで通常APIの空時末尾疑問符を保持する', async () => {
    const api = mockApi.mockReset().mockResolvedValue({ data: [] })
    vi.stubGlobal('useApi', () => api)
    await useMatchingApi().getTeamRequests(42)
    expect(api).toHaveBeenCalledWith('/api/v1/teams/42/matching/requests?')
    await useMatchingApi().getTeamRequests(42, { page: 0, size: 20 })
    expect(api).toHaveBeenLastCalledWith('/api/v1/teams/42/matching/requests?page=0&size=20')
  })

  it('完成URLで通常APIの条件付き疑問符を保持する', async () => {
    const api = mockApi.mockReset().mockResolvedValue({ data: [] })
    vi.stubGlobal('useApi', () => api)
    await useSkillApi().searchSkills('42')
    expect(api).toHaveBeenCalledWith('/api/v1/teams/42/skills/search')
    await useSkillApi().searchSkills('42', { term: '', page: 0 })
    expect(api).toHaveBeenLastCalledWith('/api/v1/teams/42/skills/search?term=&page=0')
  })

  it('完成URLで村APIの空時末尾疑問符なしを保持する', async () => {
    const api = mockApi.mockReset().mockResolvedValue({ data: [] })
    vi.stubGlobal('useApi', () => api)
    await useVillageApi().searchVillages()
    expect(api).toHaveBeenCalledWith('/api/v1/villages/search')
    await useVillageApi().searchVillages({ q: '日本 &', page: 0 })
    expect(api).toHaveBeenLastCalledWith('/api/v1/villages/search?q=%E6%97%A5%E6%9C%AC+%26&page=0')
  })
})
