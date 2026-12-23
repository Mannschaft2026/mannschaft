import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useLeagueTransfer } from '~/composables/tournament/useLeagueTransfer'

/** BE の LeagueTransferController.getTransferCandidates は direction が必須（無いと 400）。 */
const api = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)

describe('useLeagueTransfer.getCandidates', () => {
  beforeEach(() => {
    api.mockReset()
    api.mockResolvedValue({ data: [] })
  })

  it.each(['PROMOTION', 'RELEGATION'] as const)('direction=%s をクエリに付けて呼ぶ', async (direction) => {
    await useLeagueTransfer('org-1').getCandidates(7, direction)

    expect(api).toHaveBeenCalledWith(
      `/api/v1/organizations/org-1/tournaments/7/transfer-candidates?direction=${direction}`,
    )
  })
})
