import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useCommitteeApi } from '~/composables/useCommitteeApi'

const { request } = vi.hoisted(() => ({ request: vi.fn() }))
mockNuxtImport('useApi', () => () => request)

describe('委員会の状態遷移 API', () => {
  it.each(['ACTIVATE', 'CLOSE', 'ARCHIVE', 'REOPEN'] as const)('%s を action として POST する', async (action) => {
    request.mockResolvedValueOnce({ data: {} })
    await useCommitteeApi().transitionStatus(42, action)
    expect(request).toHaveBeenLastCalledWith('/api/v1/committees/42/status', { method: 'POST', body: { action } })
  })
})
