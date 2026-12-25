/**
 * S11（陣 A4-7 T8b。CMP-261217-2355）: 版付きの関数は、実際の composable と ofetch を通して応答ヘッダを受け取り、要求ヘッダを送る。
 * 既存の関数の返却型と要求は変えない。
 */
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { ofetch } from 'ofetch'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useAdminDashboardApi } from './useAdminDashboardApi'
import { useNotificationApi } from './useNotificationApi'

const fetchMock = vi.fn()
const reply = (body: unknown, view?: string) => new Response(JSON.stringify(body), {
  status: 200,
  headers: { 'content-type': 'application/json', ...(view ? { 'X-Extended-Scope-View': view } : {}) },
})

mockNuxtImport('useApi', () => () => ofetch.create({ baseURL: 'http://api.test' }))

const sentHeader = () => new Headers((fetchMock.mock.lastCall![1] as RequestInit).headers).get('X-Extended-Scope-View')

describe('版付きの API 関数', () => {
  beforeEach(() => {
    fetchMock.mockReset()
    vi.stubGlobal('fetch', fetchMock)
  })
  afterEach(() => vi.unstubAllGlobals())

  it.each(['team', 'organization'] as const)('%s のモジュール一覧・カタログは {data, view} を返す', async (scopeType) => {
    const api = useAdminDashboardApi()
    fetchMock.mockImplementation(async () => reply({ data: { modules: [], planLimit: 10 } }, 'CLOSED'))
    expect(await api.getModuleCatalogWithView(scopeType, 'a')).toEqual({ data: { modules: [], planLimit: 10 }, view: 'CLOSED' })
    expect(await api.getModuleCatalog(scopeType, 'a')).toEqual({ modules: [], planLimit: 10 })

    fetchMock.mockImplementation(async () => reply({ data: [{ moduleId: 1, moduleName: 'm', isEnabled: true }] }, 'OPEN'))
    expect(await api.listModulesWithView(scopeType, 'a')).toEqual({ data: [{ moduleId: '1', name: 'm', enabled: true }], view: 'OPEN' })
    expect(await api.listModules(scopeType, 'a')).toEqual([{ moduleId: '1', name: 'm', enabled: true }])
  })

  it('ヘッダが無い・不正な値なら view は null', async () => {
    const api = useAdminDashboardApi()
    fetchMock.mockImplementation(async () => reply({ data: {} }))
    expect((await api.getModuleCatalogWithView('team', 'a')).view).toBeNull()
    fetchMock.mockImplementation(async () => reply({ data: {} }, 'open'))
    expect((await api.getModuleCatalogWithView('team', 'a')).view).toBeNull()
  })

  it('通知種別は版を受け取り、保存に同じ版を添える', async () => {
    const api = useNotificationApi()
    fetchMock.mockImplementation(async () => reply({ data: [] }, 'CLOSED'))
    const res = await api.getTypePreferencesWithView()
    expect(res).toEqual({ data: [], view: 'CLOSED' })
    expect(await api.getTypePreferences()).toEqual({ data: [] })

    await api.updateTypePreferencesWithView([], res.view)
    expect(sentHeader()).toBe('CLOSED')
    await api.updateTypePreferencesWithView([], null)
    expect(sentHeader()).toBeNull()
    await api.updateTypePreferences([])
    expect(sentHeader()).toBeNull()
  })
})
