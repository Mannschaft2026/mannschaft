import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { useAttendanceEvaluation } from '~/composables/useAttendanceEvaluation'

const { getAtRiskStudents, notifyError } = vi.hoisted(() => ({
  getAtRiskStudents: vi.fn(),
  notifyError: vi.fn(),
}))

mockNuxtImport('useAttendanceEvaluationApi', () => () => ({ getAtRiskStudents }))
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

describe('学校出欠のリスク生徒一覧', () => {
  beforeEach(() => {
    getAtRiskStudents.mockReset()
    notifyError.mockReset()
  })

  it.each([
    [{ statusCode: 403 }, 'forbidden'],
    [{ statusCode: 500 }, 'error'],
  ])('取得失敗 %o では空一覧を成功扱いせず、再取得で復帰する', async (error, phase) => {
    getAtRiskStudents.mockResolvedValueOnce([{ studentUserId: 42 }])
      .mockRejectedValueOnce(error)
      .mockResolvedValueOnce([])
    const state = useAttendanceEvaluation(ref('school'))
    await state.loadAtRiskStudents('school')
    expect(state.atRiskStudents.value).toHaveLength(1)
    await state.loadAtRiskStudents('school')
    expect(state.listPhase.value).toBe(phase)
    expect(state.atRiskStudents.value).toEqual([])
    await state.loadAtRiskStudents('school')
    expect(state.listPhase.value).toBe('ready')
    expect(state.atRiskStudents.value).toEqual([])
  })

  it('学校切替後の取得中に前の応答が失敗しても表示状態を変えない', async () => {
    const former = Promise.withResolvers<never>()
    const current = Promise.withResolvers<[]>()
    getAtRiskStudents.mockReturnValueOnce(former.promise).mockReturnValueOnce(current.promise)
    const teamSlug = ref('former')
    const state = useAttendanceEvaluation(teamSlug)
    const oldLoad = state.loadAtRiskStudents('former')
    teamSlug.value = 'current'
    const newLoad = state.loadAtRiskStudents('current')
    former.reject({ statusCode: 500 })
    await oldLoad
    expect(state.loading.value).toBe(true)
    expect(notifyError).not.toHaveBeenCalled()
    current.resolve([])
    await newLoad
    expect(state.listPhase.value).toBe('ready')
  })
  it('フィルター変更後に届いた古い成功応答で新しい一覧を上書きしない', async () => {
    const former = Promise.withResolvers<[{ studentUserId: number }]>()
    getAtRiskStudents.mockReturnValueOnce(former.promise)
      .mockResolvedValueOnce([{ studentUserId: 42 }])
    const state = useAttendanceEvaluation(ref('school'))
    const oldLoad = state.loadAtRiskStudents('school')
    state.statusFilter.value = ['RISK']
    await state.loadAtRiskStudents('school')
    former.resolve([{ studentUserId: 9 }])
    await oldLoad
    expect(state.listPhase.value).toBe('ready')
    expect(state.atRiskStudents.value).toEqual([{ studentUserId: 42 }])
  })

})
