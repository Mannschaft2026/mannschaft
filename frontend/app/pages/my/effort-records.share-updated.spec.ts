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
const rec = (id: string, value: string, state = 'PENDING', version = 1) => ({
  id, version, recordedOn: '2026-11-24', definition, values: [{ fieldKey: 'minutes', value }],
  privateNote: null, share: { id: `s-${id}`, state, version: 0 },
})
const lm = vi.hoisted(() => ({ list: null as null | ((...a: unknown[]) => Promise<unknown>) }))
mockNuxtImport('useEffortRecordApi', () => () => ({
  listPresets: vi.fn().mockResolvedValue({ data: [definition] }),
  list: (...a: unknown[]) => lm.list ? lm.list(...a) : Promise.resolve({ data: [rec('A', '10'), rec('B', '20')], meta: { hasNext: false } }),
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))
const routeState = vi.hoisted(() => ({ query: {} as Record<string, string> }))
mockNuxtImport('useRoute', () => () => ({ path: '/my/effort-records', params: {}, query: routeState.query }))

type Vm = { loadRecords: (reset: boolean) => Promise<void>; recordedOn: Date | null; isDirty: boolean; tab: string; startEdit: (r: unknown) => void; editing: { id: string } | null; records: Array<{ id: string; share?: { state?: string } }> }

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

  it('別端末で内容が変わった同じ原本の応答では、共有状態だけ取り込み、フォームの基準 version は進めない', async () => {
    const w = await mountSuspended(Page, { global: { stubs: { PageHeader: true, EffortSharePanel: true } } })
    try {
      await flushPromises()
      const vm = w.vm as unknown as Vm
      vm.startEdit(rec('B', '20'))
      await flushPromises()
      w.findComponent({ name: 'EffortSharePanel' }).vm.$emit('updated', rec('B', '99', 'VISIBLE', 2))
      await flushPromises()
      const editing = vm.editing as unknown as { version: number; values: Array<{ value: string }>; share: { state: string } }
      expect(editing.version).toBe(1)
      expect(editing.values[0]!.value).toBe('20')
      expect(editing.share.state).toBe('VISIBLE')

      // 内容が同じなら（共有操作で version だけ進んだ）基準も進める
      w.findComponent({ name: 'EffortSharePanel' }).vm.$emit('updated', rec('B', '20', 'VISIBLE', 3))
      await flushPromises()
      expect((vm.editing as unknown as { version: number }).version).toBe(3)
    } finally {
      w.unmount()
    }
  })

  it('記録日を空にしても差分判定で例外にならず、変更ありとして扱う', async () => {
    const w = await mountSuspended(Page, { global: { stubs: { PageHeader: true, EffortSharePanel: true } } })
    try {
      await flushPromises()
      const vm = w.vm as unknown as Vm
      vm.startEdit(rec('B', '20'))
      await flushPromises()
      expect(vm.isDirty).toBe(false)
      vm.recordedOn = null
      await flushPromises()
      expect(() => vm.isDirty).not.toThrow()
      expect(vm.isDirty).toBe(true)
    } finally {
      w.unmount()
    }
  })

  it('?tab=review で開くと振り返りタブを表示する（ウィジェットの「振り返る」）', async () => {
    routeState.query = { tab: 'review' }
    const w = await mountSuspended(Page, { global: { stubs: { PageHeader: true, EffortSharePanel: true } } })
    try {
      await flushPromises()
      expect(w.find('[data-testid="effort-tab-review"]').attributes('aria-selected')).toBe('true')
    } finally {
      w.unmount()
    }
  })

  it('手元の原本より古い応答（保存前に始まった確認）では、一覧も編集中の原本も巻き戻さない', async () => {
    const w = await mountSuspended(Page, { global: { stubs: { PageHeader: true, EffortSharePanel: true } } })
    try {
      await flushPromises()
      const vm = w.vm as unknown as Vm
      vm.startEdit(rec('B', '20', 'PENDING', 2))
      await flushPromises()
      vm.records.splice(1, 1, rec('B', '20', 'PENDING', 2) as never)
      w.findComponent({ name: 'EffortSharePanel' }).vm.$emit('updated', rec('B', '20', 'VISIBLE', 1))
      await flushPromises()
      expect((vm.editing as unknown as { share: { state: string } }).share.state).toBe('PENDING')
      expect(vm.records.find((r) => r.id === 'B')?.share?.state).toBe('PENDING')
    } finally {
      w.unmount()
    }
  })

  it('共有の更新より前に作られた遅い一覧応答は、手元の新しい行（確定済みの共有状態）を巻き戻さない', async () => {
    const w = await mountSuspended(Page, { global: { stubs: { PageHeader: true, EffortSharePanel: true } } })
    try {
      await flushPromises()
      const vm = w.vm as unknown as Vm
      let resolveList!: (v: unknown) => void
      lm.list = () => new Promise((res) => { resolveList = res })
      const reload = vm.loadRecords(true)
      vm.startEdit(rec('A', '10'))
      await flushPromises()
      const visible = { ...rec('A', '10', 'VISIBLE'), share: { id: 's-A', state: 'VISIBLE', version: 1 } }
      w.findComponent({ name: 'EffortSharePanel' }).vm.$emit('updated', visible)
      await flushPromises()
      resolveList({ data: [rec('A', '10'), rec('B', '20')], meta: { hasNext: false } })
      await reload
      await flushPromises()
      expect(vm.records.find((r) => r.id === 'A')?.share?.state).toBe('VISIBLE')
      expect(vm.records.find((r) => r.id === 'B')).toBeTruthy()
    } finally {
      lm.list = null
      w.unmount()
    }
  })
})
