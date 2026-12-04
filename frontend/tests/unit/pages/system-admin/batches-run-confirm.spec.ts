import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import BatchesPage from '~/pages/system-admin/batches.vue'

/** ALZ-4: 実行・同期実行は、バッチ名を示した確認ダイアログを経てから起動する。 */
const api = vi.hoisted(() => ({
  listBatches: vi.fn(),
  trigger: vi.fn(),
  getStatus: vi.fn(),
  confirm: vi.fn(),
}))
mockNuxtImport('useSystemAdminBatchApi', () => () => ({
  listBatches: api.listBatches, trigger: api.trigger, getStatus: api.getStatus,
}))
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction: api.confirm }))
mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(), error: vi.fn(), warn: vi.fn(), info: vi.fn(),
}))

const batch = {
  name: 'shift-overlap-assignment-restore-once', description: 'd', schedulerLockName: null,
  lastStatus: null, lastStartedAt: null, lastFinishedAt: null,
}

async function mountPage() {
  const wrapper = await mountSuspended(BatchesPage)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  api.listBatches.mockResolvedValue({ data: [batch] })
  api.trigger.mockResolvedValue({ httpStatus: 200, data: { status: 'COMPLETED', message: 'ok' } })
})

describe('バッチ管理 — 実行前の確認', () => {
  it.each([
    ['run', false],
    ['run-sync', true],
  ])('%s を押しても確認前は起動せず、確認文にバッチ名が入る。承諾すると sync=%s で起動する', async (testId, sync) => {
    const wrapper = await mountPage()
    await wrapper.find(`[data-test="${testId}-${batch.name}"]`).trigger('click')

    expect(api.trigger).not.toHaveBeenCalled()
    expect(api.confirm).toHaveBeenCalledTimes(1)
    const options = api.confirm.mock.calls[0]![0] as { message: string; onAccept: () => Promise<void> }
    expect(options.message).toContain(batch.name)

    await options.onAccept()
    expect(api.trigger).toHaveBeenCalledWith(batch.name, { sync })
  })
})
