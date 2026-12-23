import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useTimelineApi } from '~/composables/useTimelineApi'

const api = vi.fn()

mockNuxtImport('useApi', () => () => api)

// CMP-261216-0922: BE の POST /pin は @RequestParam boolean pinned が必須。送らないと 400 になる。
describe('useTimelineApi#pinPost は BE のピン留めの契約に合わせる', () => {
  beforeEach(() => {
    api.mockReset().mockResolvedValue({ data: {} })
  })

  it.each([true, false])('次の状態 pinned=%s をクエリで送る', async (pinned) => {
    await useTimelineApi().pinPost(12, pinned)
    expect(api).toHaveBeenCalledWith('/api/v1/timeline/posts/12/pin', { method: 'POST', query: { pinned } })
  })
})
