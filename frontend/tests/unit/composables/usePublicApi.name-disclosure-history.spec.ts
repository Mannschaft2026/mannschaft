import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { usePublicApi } from '~/composables/usePublicApi'
import type { NameDisclosureChangeLogResponse } from '~/types/public'

const api = vi.fn()

mockNuxtImport('useApi', () => () => api)

/** 変更者が退会して強匿名化された履歴行（changedBy が null）と、在籍者の行。 */
const history: NameDisclosureChangeLogResponse[] = [
  {
    id: '00000000-0000-7000-8000-000000000001',
    oldMode: 'DISPLAY_NAME',
    newMode: 'REAL_NAME',
    confirmed: true,
    changedBy: null,
    changedAt: '2026-01-02T03:04:05',
  },
  {
    id: '00000000-0000-7000-8000-000000000002',
    oldMode: 'REAL_NAME',
    newMode: 'DISPLAY_NAME',
    confirmed: false,
    changedBy: 77,
    changedAt: '2026-02-03T04:05:06',
  },
]

describe('usePublicApi 名義切替履歴（退会者の changedBy は null）', () => {
  beforeEach(() => {
    api.mockReset()
    api.mockResolvedValue(history)
  })

  it('チーム履歴は changedBy=null の行をそのまま返す', async () => {
    const result = await usePublicApi().fetchTeamNameDisclosureHistory('10')
    expect(api).toHaveBeenCalledWith('/api/v1/admin/teams/10/supporter-name-disclosure/history')
    expect(result.map((r) => r.changedBy)).toEqual([null, 77])
  })

  it('組織履歴は changedBy=null の行をそのまま返す', async () => {
    const result = await usePublicApi().fetchOrganizationNameDisclosureHistory('20')
    expect(api).toHaveBeenCalledWith('/api/v1/admin/organizations/20/supporter-name-disclosure/history')
    expect(result.map((r) => r.changedBy)).toEqual([null, 77])
  })
})
