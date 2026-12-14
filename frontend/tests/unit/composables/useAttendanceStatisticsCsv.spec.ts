import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ref } from 'vue'
import { useAttendanceStatistics } from '~/composables/useAttendanceStatistics'

const { api, downloadBlob, notifyError } = vi.hoisted(() => ({
  api: vi.fn(),
  downloadBlob: vi.fn(),
  notifyError: vi.fn(),
}))

mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ error: notifyError }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
vi.mock('~/utils/downloadBlob', () => ({ downloadBlob }))

describe('学校出欠統計のCSV', () => {
  const from = '2026-04-01'
  const to = '2026-04-30'

  beforeEach(() => {
    api.mockReset()
    downloadBlob.mockReset()
    notifyError.mockReset()
  })

  it('認証付きCSVの取得完了を待ち、二重操作でも既存名で一度だけ保存する', async () => {
    const request = Promise.withResolvers<Blob>()
    const blob = new Blob(['日付,出席\n2026-04-01,1\n'], { type: 'text/csv; charset=utf-8' })
    api.mockReturnValue(request.promise)
    const state = useAttendanceStatistics(ref('school'))
    const pending = state.downloadCsv(from, to)
    await state.downloadCsv(from, to)
    expect(state.exporting.value).toBe(true)
    expect(api).toHaveBeenCalledExactlyOnceWith(
      `/api/v1/teams/school/attendance/export?from=${from}&to=${to}`,
      { responseType: 'blob' },
    )
    expect(downloadBlob).not.toHaveBeenCalled()
    request.resolve(blob)
    await pending
    expect(downloadBlob).toHaveBeenCalledExactlyOnceWith(blob, `attendance_${from}_${to}.csv`)
    expect(state.exporting.value).toBe(false)
  })

  it.each([{ statusCode: 403 }, { statusCode: 500 }, new TypeError('fetch failed')])('CSVの取得失敗 %o を通知し、ファイルを作らない', async (error) => {
    api.mockRejectedValue(error)
    const state = useAttendanceStatistics(ref('school'))
    await state.downloadCsv(from, to)
    expect(notifyError).toHaveBeenCalledTimes(1)
    expect(downloadBlob).not.toHaveBeenCalled()
    expect(state.exporting.value).toBe(false)
  })
})
