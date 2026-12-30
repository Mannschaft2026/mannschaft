import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { useScopeNumericId } from '~/composables/useScopeNumericId'

const { getTeam, getOrganization } = vi.hoisted(() => ({
  getTeam: vi.fn(),
  getOrganization: vi.fn(),
}))

vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => ({ getTeam }) }))
vi.mock('~/composables/useOrganizationApi', () => ({
  useOrganizationApi: () => ({ getOrganization }),
}))

beforeEach(() => {
  getTeam.mockReset()
  getOrganization.mockReset()
  // Nuxt の auto-import を使わない環境でも同じ依存を使う
  vi.stubGlobal('useTeamApi', () => ({ getTeam }))
  vi.stubGlobal('useOrganizationApi', () => ({ getOrganization }))
})
afterEach(() => vi.unstubAllGlobals())

describe('useScopeNumericId', () => {
  it('数値と数値文字列は API を呼ばずそのまま返す', async () => {
    const { resolveScopeNumericId } = useScopeNumericId()
    expect(await resolveScopeNumericId('TEAM', 7)).toBe(7)
    expect(await resolveScopeNumericId('ORGANIZATION', '42')).toBe(42)
    expect(getTeam).not.toHaveBeenCalled()
    expect(getOrganization).not.toHaveBeenCalled()
  })

  it('slug は種類に応じた詳細 API の numericId へ解決する', async () => {
    getTeam.mockResolvedValue({ data: { numericId: 11 } })
    getOrganization.mockResolvedValue({ data: { numericId: 22 } })
    const { resolveTeamNumericId, resolveOrgNumericId, resolveScopeNumericId } = useScopeNumericId()
    expect(await resolveTeamNumericId('my-team')).toBe(11)
    expect(await resolveOrgNumericId('my-org')).toBe(22)
    expect(await resolveScopeNumericId('organizations', 'other-org')).toBe(22)
    expect(getTeam).toHaveBeenCalledWith('my-team')
    expect(getOrganization).toHaveBeenCalledWith('my-org')
  })

  it('同一 slug の並行解決は 1 回の API 呼び出しを共有する', async () => {
    let resolveApi: (v: unknown) => void = () => {}
    getTeam.mockReturnValue(new Promise((r) => { resolveApi = r }))
    const { resolveTeamNumericId } = useScopeNumericId()
    const a = resolveTeamNumericId('same')
    const b = resolveTeamNumericId('same')
    resolveApi({ data: { numericId: 5 } })
    expect(await Promise.all([a, b])).toEqual([5, 5])
    expect(getTeam).toHaveBeenCalledTimes(1)
  })

  it('同じ slug でもチームと組織は別のキャッシュ（取り違えない）', async () => {
    getTeam.mockResolvedValue({ data: { numericId: 1 } })
    getOrganization.mockResolvedValue({ data: { numericId: 2 } })
    const { resolveTeamNumericId, resolveOrgNumericId } = useScopeNumericId()
    expect(await resolveTeamNumericId('x')).toBe(1)
    expect(await resolveOrgNumericId('x')).toBe(2)
  })

  it('失敗はキャッシュに残さず、次の呼び出しで再試行できる', async () => {
    getTeam.mockRejectedValueOnce(new Error('boom')).mockResolvedValueOnce({ data: { numericId: 9 } })
    const { resolveTeamNumericId } = useScopeNumericId()
    await expect(resolveTeamNumericId('flaky')).rejects.toThrow('boom')
    await Promise.resolve() // 失敗時のキャッシュ破棄（catch ハンドラ）を待つ
    expect(await resolveTeamNumericId('flaky')).toBe(9)
    expect(getTeam).toHaveBeenCalledTimes(2)
  })

  it.each([undefined, 0, -3, 1.5, Number.NaN])('numericId が %s なら例外にする', async (bad) => {
    getOrganization.mockResolvedValue({ data: { numericId: bad } })
    const { resolveOrgNumericId } = useScopeNumericId()
    await expect(resolveOrgNumericId('no-id')).rejects.toThrow('numericId is unavailable')
  })

  it.each(['PERSONAL', 'personal', 'users', ''])('team / organization 以外の種類 %s は例外にする（組織扱いにしない）', async (kind) => {
    const { resolveScopeNumericId } = useScopeNumericId()
    await expect(resolveScopeNumericId(kind, 'a-slug')).rejects.toThrow('Unsupported scope type')
    await expect(resolveScopeNumericId(kind, 5)).rejects.toThrow('Unsupported scope type')
    expect(getOrganization).not.toHaveBeenCalled()
    expect(getTeam).not.toHaveBeenCalled()
  })

  it('ID と正式名を一緒に返し、ID だけの解決と合わせても詳細の取得は1回', async () => {
    getTeam.mockResolvedValue({ data: { numericId: 11, basicInfo: { name: '青空FC' } } })
    getOrganization.mockResolvedValue({ data: { numericId: 22, basicInfo: { name: '青空協会' } } })
    const { resolveScopeNumericId, resolveScopeNumericIdAndName } = useScopeNumericId()
    expect(await resolveScopeNumericIdAndName('TEAM', 'x')).toEqual({ id: 11, name: '青空FC' })
    expect(await resolveScopeNumericId('TEAM', 'x')).toBe(11)
    expect(await resolveScopeNumericIdAndName('ORGANIZATION', 'x')).toEqual({ id: 22, name: '青空協会' })
    expect(getTeam).toHaveBeenCalledTimes(1)
    expect(getOrganization).toHaveBeenCalledTimes(1)
  })

  it('名前が無い応答と数値の指定では name は null（数値は API を呼ばない）', async () => {
    getTeam.mockResolvedValue({ data: { numericId: 11 } })
    const { resolveScopeNumericIdAndName } = useScopeNumericId()
    expect(await resolveScopeNumericIdAndName('TEAM', 'x')).toEqual({ id: 11, name: null })
    expect(await resolveScopeNumericIdAndName('TEAM', 7)).toEqual({ id: 7, name: null })
    expect(getTeam).toHaveBeenCalledTimes(1)
  })
})
