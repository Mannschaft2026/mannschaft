// @vitest-environment node
import { afterEach, describe, expect, it, vi } from 'vitest'
import { buildApiQuery, buildApiQuerySuffix, buildNonEmptyApiQuerySuffix } from './apiQuery'
import { buildVillageApiQuery } from '../composables/village/villageQuery'
import { buildQuery } from '../composables/chat/chatQuery'
import { useSkillApi } from '../composables/useSkillApi'
import { useMatchingApi } from '../composables/useMatchingApi'
import { useVillageApi } from '../composables/village/useVillageApi'

import { usePerformanceApi } from '../composables/usePerformanceApi'

import { useTicketApi } from '../composables/useTicketApi'

import { useReceiptApi } from '../composables/useReceiptApi'

import { usePromotionApi } from '../composables/usePromotionApi'

import { useServiceRecordApi } from '../composables/useServiceRecordApi'

import { useFriendForwardApi } from '../composables/useFriendForwardApi'

import { useFriendTeamsApi } from '../composables/useFriendTeamsApi'

import { useTranslationApi } from '../composables/useTranslationApi'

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

describe('追加共通化APIのクエリ契約', () => {
  it('接頭疑問符付き共通関数は空文字を保持しnullishだけを省く', () => {
    const params = Object.freeze({
      nil: null,
      missing: undefined,
      empty: '',
      zero: 0,
      flag: false,
      term: '日本 &',
      list: ['a', 'b'],
    })
    expect(buildApiQuerySuffix(params)).toBe(
      '?empty=&zero=0&flag=false&term=%E6%97%A5%E6%9C%AC+%26&list=a%2Cb',
    )
    expect(params.empty).toBe('')
    for (const empty of [undefined, {}, { nil: null, missing: undefined }])
      expect(buildApiQuerySuffix(empty)).toBe('')
  })

  it('空文字を省く中立関数と村の既存exportは同じ関数である', () => {
    expect(buildVillageApiQuery).toBe(buildNonEmptyApiQuerySuffix)
    expect(
      buildNonEmptyApiQuerySuffix(
        Object.freeze({ empty: '', zero: 0, flag: false, list: ['a', 'b'] }),
      ),
    ).toBe('?zero=0&flag=false&list=a%2Cb')
    for (const empty of [undefined, null, {}, { nil: null, empty: '' }])
      expect(buildNonEmptyApiQuerySuffix(empty)).toBe('')
  })

  it('両接頭疑問符付き関数でも変換例外を同一のまま伝搬する', () => {
    const failure = new Error('変換不可')
    const params = Object.freeze({
      value: {
        toString() {
          throw failure
        },
      },
    })
    expect(() => buildApiQuerySuffix(params)).toThrow(failure)
    expect(() => buildNonEmptyApiQuerySuffix(params)).toThrow(failure)
  })

  it('引数省略可の5 APIは完成URLの末尾疑問符と値を保持する', async () => {
    const api = mockApi.mockReset().mockResolvedValue({ data: [] })
    vi.stubGlobal('useApi', () => api)
    const cases = [
      {
        call: (params?: Record<string, unknown>) => usePerformanceApi().getTeamStats('42', params),
        path: '/api/v1/teams/42/performance/stats',
      },
      {
        call: (params?: Record<string, unknown>) => useTicketApi().getBooks('42', params),
        path: '/api/v1/teams/42/ticket-books',
      },
      {
        call: (params?: Record<string, unknown>) => useReceiptApi().getReceiptQueue(params),
        path: '/api/v1/admin/receipt-queue',
      },
      {
        call: (params?: Record<string, unknown>) =>
          usePromotionApi().getPromotions('team', '42', params),
        path: '/api/v1/teams/42/promotions',
      },
      {
        call: (params?: Record<string, unknown>) =>
          usePromotionApi().getPromotions('organization', '42', params),
        path: '/api/v1/organizations/42/promotions',
      },
      {
        call: (params?: Record<string, unknown>) => useServiceRecordApi().getRecords('42', params),
        path: '/api/v1/teams/42/service-records',
      },
    ]
    const params = Object.freeze({
      nil: null,
      missing: undefined,
      empty: '',
      zero: 0,
      flag: false,
      term: '日本 &',
    })
    for (const { call, path } of cases) {
      await call()
      expect(api).toHaveBeenLastCalledWith(`${path}?`)
      await call({})
      expect(api).toHaveBeenLastCalledWith(`${path}?`)
      await call(params)
      expect(api).toHaveBeenLastCalledWith(
        `${path}?empty=&zero=0&flag=false&term=%E6%97%A5%E6%9C%AC+%26`,
      )
    }
    expect(params).toEqual({
      nil: null,
      missing: undefined,
      empty: '',
      zero: 0,
      flag: false,
      term: '日本 &',
    })
  })

  it('フレンド2 APIは値が残る場合だけ疑問符を付ける', async () => {
    const api = mockApi.mockReset().mockResolvedValue({ data: [] })
    vi.stubGlobal('useApi', () => api)
    for (const { call, path } of [
      {
        call: useFriendForwardApi().listForwardExports,
        path: '/api/v1/teams/42/friend-forward-exports',
      },
      { call: useFriendTeamsApi().listFriends, path: '/api/v1/teams/42/friends' },
    ]) {
      await call('42')
      expect(api).toHaveBeenLastCalledWith(path)
      await call('42', Object.freeze({ page: 0, size: 20 }))
      expect(api).toHaveBeenLastCalledWith(`${path}?page=0&size=20`)
    }
  })

  it('翻訳APIは村と同じく空文字を省き完成URLを維持する', async () => {
    const api = mockApi.mockReset().mockResolvedValue({ data: [] })
    vi.stubGlobal('useApi', () => api)
    const translation = useTranslationApi()
    await translation.listTranslations('42')
    expect(api).toHaveBeenLastCalledWith('/api/v1/organizations/42/translations')
    await translation.listTranslations('42', { status: '', language: '' })
    expect(api).toHaveBeenLastCalledWith('/api/v1/organizations/42/translations')
    await translation.listTranslations(
      '42',
      Object.freeze({ status: '', language: '日本 &', page: 0 }),
    )
    expect(api).toHaveBeenLastCalledWith(
      '/api/v1/organizations/42/translations?language=%E6%97%A5%E6%9C%AC+%26&page=0',
    )
  })
})
