import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import BatchJobsIndexPage from '~/pages/system-admin/batch-jobs/index.vue'
import BatchJobsDetailPage from '~/pages/system-admin/batch-jobs/[id].vue'

/**
 * CMP-261202-1953: 配信済みの旧失敗通知の URL（/system-admin/batch-jobs と /system-admin/batch-jobs/<ID>）が
 * 404 にならず、実在する /system-admin/batches へ replace 転送されることを固定する。
 *
 *   BJ-001 /system-admin/batch-jobs は /system-admin/batches へ replace 転送する
 *   BJ-002 /system-admin/batch-jobs/<ID> も /system-admin/batches へ replace 転送する（ID からバッチ名を引く API は無いので一覧へ）
 */
const navigateToMock = vi.hoisted(() => vi.fn())
mockNuxtImport('navigateTo', () => navigateToMock)

describe('pages/system-admin/batch-jobs — 旧 URL の互換転送', () => {
  beforeEach(() => navigateToMock.mockReset())

  it('BJ-001: /system-admin/batch-jobs は /system-admin/batches へ replace 転送する', async () => {
    await mountSuspended(BatchJobsIndexPage)
    expect(navigateToMock).toHaveBeenCalledWith('/system-admin/batches', { replace: true })
  })

  it('BJ-002: /system-admin/batch-jobs/<ID> も /system-admin/batches へ replace 転送する', async () => {
    await mountSuspended(BatchJobsDetailPage)
    expect(navigateToMock).toHaveBeenCalledWith('/system-admin/batches', { replace: true })
  })
})
