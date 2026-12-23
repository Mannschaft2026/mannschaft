import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import MaintenancePage from '~/pages/admin/maintenance.vue'

/**
 * メンテナンス予定のモードは BE の MaintenanceMode（READ_ONLY / MAINTENANCE）と同じ値を送り、
 * 一覧・選択肢とも同じ表示名で出す（設計書 F10.1 maintenance_schedules.mode）。
 */
const { api } = vi.hoisted(() => ({
  api: {
    getMaintenanceSchedules: vi.fn(),
    createMaintenanceSchedule: vi.fn(),
    updateMaintenanceSchedule: vi.fn(),
  },
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))

const schedule = (id: number, mode: string) => ({
  id, title: `予定${id}`, message: '', mode, status: 'SCHEDULED',
  startsAt: '2099-01-01T10:00:00', endsAt: '2099-01-01T12:00:00',
})

async function mountPage(modes: string[] = []) {
  api.getMaintenanceSchedules.mockResolvedValue({ data: modes.map((mode, i) => schedule(i + 1, mode)) })
  const wrapper = await mountSuspended(MaintenancePage)
  await flushPromises()
  // ダイアログの中身は body へ移されるため、DOM ではなくコンポーネントで探す
  const select = () => wrapper.findComponent({ name: 'Select' })
  const click = async (label: string) => {
    await wrapper.findAllComponents({ name: 'Button' }).find((b) => b.props('label') === label)!.trigger('click')
    await flushPromises()
  }
  const edit = async (row: number) => {
    await wrapper.findAll('tbody tr')[row]!.find('button:has(.pi-pencil)').trigger('click')
    await flushPromises()
  }
  const choose = async (mode: string) => {
    select().vm.$emit('update:modelValue', mode)
    await flushPromises()
  }
  return { wrapper, select, click, edit, choose }
}

describe('メンテナンス予定のモード', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、テスト1件の制限時間を超えることがあるため先に済ませる
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    await $i18n.setLocale('ja')
  }, 60_000)

  beforeEach(async () => {
    vi.clearAllMocks()
    await useNuxtApp().$i18n.setLocale('ja')
  })

  it('選択肢は READ_ONLY と MAINTENANCE の2つで、初期値のまま作成すると READ_ONLY を送る', async () => {
    const { select, click } = await mountPage()
    await click('新規作成')
    expect(select().props('options')).toEqual([
      { label: '読み取り専用', value: 'READ_ONLY' },
      { label: '完全メンテナンス', value: 'MAINTENANCE' },
    ])
    expect(select().props('modelValue')).toBe('READ_ONLY')
    await click('作成')
    expect(api.createMaintenanceSchedule).toHaveBeenCalledWith(expect.objectContaining({ mode: 'READ_ONLY' }))
  })

  it('選んだモードがそのまま作成の API に送られ、次に開くと初期値へ戻る', async () => {
    const { select, click, choose } = await mountPage()
    await click('新規作成')
    await choose('MAINTENANCE')
    await click('作成')
    expect(api.createMaintenanceSchedule).toHaveBeenCalledWith(expect.objectContaining({ mode: 'MAINTENANCE' }))
    await click('新規作成')
    expect(select().props('modelValue')).toBe('READ_ONLY')
  })

  it.each([
    ['ja', ['読み取り専用', '完全メンテナンス', 'UNKNOWN']],
    ['en', ['Read-only', 'Full maintenance', 'UNKNOWN']],
  ] as const)('%s: 一覧のモード列は表示名で出し、未知の値はそのまま出す', async (locale, labels) => {
    await useNuxtApp().$i18n.setLocale(locale)
    const { wrapper } = await mountPage(['READ_ONLY', 'MAINTENANCE', 'UNKNOWN'])
    expect(wrapper.findAll('tbody tr').map((tr) => tr.findAll('td')[1]!.text())).toEqual(labels)
  })

  it.each(['READ_ONLY', 'MAINTENANCE'])('編集は %s を選択済みで開き、そのまま更新しても保たれる', async (mode) => {
    const { select, click, edit } = await mountPage([mode])
    await edit(0)
    expect(select().props('modelValue')).toBe(mode)
    await click('更新')
    expect(api.updateMaintenanceSchedule).toHaveBeenCalledWith(1, expect.objectContaining({ mode }))
  })
})
