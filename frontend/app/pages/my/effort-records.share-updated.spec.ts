/**
 * F06.4.1 PR-4: 共有状態の応答（確定・再試行・取消・ポーリング）の反映先。
 * 記録Aの遅延応答で、編集中の記録Bの編集対象（原本）を Aへ差し替えない（Bの入力で Aを上書きさせない）。
 */
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'
import Page from './effort-records.vue'

vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const definition = {
  definitionUuid: '00000000-0000-4000-8000-000000000010',
  templateName: '勉強',
  revision: 1,
  fields: [{ fieldKey: 'minutes', label: '時間', type: 'NUMBER' }],
}
const rec = (id: string, value: string, state = 'PENDING') => ({
  id, version: 1, recordedOn: '2026-11-24', definition, values: [{ fieldKey: 'minutes', value }],
  privateNote: null, share: { id: `s-${id}`, state, version: 0 },
})
mockNuxtImport('useEffortRecordApi', () => () => ({
  listPresets: vi.fn().mockResolvedValue({ data: [definition] }),
  list: vi.fn().mockResolvedValue({ data: [rec('A', '10'), rec('B', '20')], meta: { hasNext: false } }),
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))

type Vm = { startEdit: (r: unknown) => void; editing: { id: string } | null; records: Array<{ id: string; share?: { state?: string } }> }

describe('/my/effort-records 共有状態の応答の反映', () => {
  it('別の原本（A）の遅延応答は一覧だけ更新し、編集中（B）の編集対象は差し替えない', async () => {
    const w = await mountSuspended(Page, { global: { stubs: { PageHeader: true, EffortSharePanel: true } } })
    try {
      await flushPromises()
      const vm = w.vm as unknown as Vm
      vm.startEdit(rec('B', '20'))
      await flushPromises()
      const panel = w.findComponent({ name: 'EffortSharePanel' })
      expect(panel.exists()).toBe(true)
      panel.vm.$emit('updated', rec('A', '10', 'VISIBLE'))
      await flushPromises()
      expect(vm.editing?.id).toBe('B')
      expect(vm.records.find((r) => r.id === 'A')?.share?.state).toBe('VISIBLE')

      // 同じ ID の応答は編集対象へ反映する
      panel.vm.$emit('updated', rec('B', '20', 'VISIBLE'))
      await flushPromises()
      expect(vm.editing?.id).toBe('B')
      expect((vm.editing as unknown as { share: { state: string } }).share.state).toBe('VISIBLE')
    } finally {
      w.unmount()
    }
  })
})
