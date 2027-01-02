import { describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { effectScope, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { useShiftAuthoringCandidates } from './useShiftAuthoringCandidates'
const mocks = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => mocks.api)

describe('候補取得の世代管理', () => {
  it('日付変更より古い成功・失敗を捨て、最新の失敗から再試行できる', async () => {
    let finishOld: (value: unknown) => void = () => {}
    mocks.api.mockReset().mockImplementationOnce(() => new Promise((resolve) => { finishOld = resolve }))
      .mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce({ data: { date: '2026-10-02', candidates: [{ userId: 2 }] } })
    const date = ref('2026-10-01')
    const scope = effectScope()
    const state = scope.run(() => useShiftAuthoringCandidates(ref(10), date, ref(true)))!
    date.value = '2026-10-02'
    await flushPromises()
    expect(state.error.value).toBeInstanceOf(Error)
    finishOld({ data: { candidates: [{ userId: 1 }] } })
    await flushPromises()
    expect(state.candidates.value).toEqual([])
    await state.reload()
    expect(state.candidates.value).toEqual([{ userId: 2 }])
    scope.stop()
  })
  it('権限なしでは要求せず、権限失効後の応答も反映しない', async () => {
    mocks.api.mockReset()
    let finish: (value: unknown) => void = () => {}
    mocks.api.mockImplementation(() => new Promise((resolve) => { finish = resolve }))
    const enabled = ref(false)
    const scope = effectScope()
    const state = scope.run(() => useShiftAuthoringCandidates(ref(10), ref('2026-10-01'), enabled))!
    expect(mocks.api).not.toHaveBeenCalled()
    enabled.value = true
    enabled.value = false
    finish({ data: { candidates: [{ userId: 1 }] } })
    await flushPromises()
    expect(state.candidates.value).toEqual([])
    expect(state.loading.value).toBe(false)
    scope.stop()
  })
})
