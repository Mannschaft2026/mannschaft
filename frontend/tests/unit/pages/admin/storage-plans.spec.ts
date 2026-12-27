import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import StoragePlansPage from '~/pages/admin/storage-plans.vue'
import { fromCapacity, toCapacity } from '~/utils/storageCapacity'

/** CMP-261224-1648: 運営のストレージプラン画面（一覧・名前と容量の編集・全体の使用状況）。 */
const { api, notice, confirmAction } = vi.hoisted(() => ({
  api: { getStoragePlans: vi.fn(), updateStoragePlan: vi.fn(), getStorageUsage: vi.fn() },
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  confirmAction: vi.fn(),
}))
mockNuxtImport('useStoragePlanApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction }))

const GB = 1024 ** 3
const plan = (over: Record<string, unknown> = {}) => ({
  id: 1, name: 'フリー', scopeLevel: 'TEAM', includedBytes: 5 * GB, maxBytes: 5 * GB, isDefault: true, sortOrder: 1, ...over,
})
const usage = (over: Record<string, unknown> = {}) => ({
  scopeType: 'TEAM', scopeId: 10, scopeName: 'サッカー部', planId: 1, planName: 'フリー',
  usedBytes: GB, fileCount: 3, includedBytes: 5 * GB, usagePercent: 20, ...over,
})
const page = <T>(data: T[], total = data.length) => ({ data, meta: { total, page: 0, size: 20, totalPages: 1 } })

let wrapper: VueWrapper | undefined
async function mount() {
  wrapper = await mountSuspended(StoragePlansPage, { attachTo: document.body })
  await flushPromises()
  return wrapper
}
const dialog = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')].at(-1)!
async function press(element: Element | null | undefined) {
  ;(element as HTMLElement).click()
  await flushPromises()
}
const find = (testid: string) => document.querySelector<HTMLElement>(`[data-testid="${testid}"]`)
async function input(testid: string, value: string) {
  const root = find(testid)!
  const element = (root.tagName === 'INPUT' ? root : root.querySelector('input')) as HTMLInputElement
  element.value = value
  element.dispatchEvent(new Event('input'))
  element.dispatchEvent(new Event('blur'))
  await flushPromises()
}
async function openEdit() {
  await press(find('plan-edit-1'))
}
async function openUsageTab() {
  const tab = [...document.querySelectorAll<HTMLElement>('[role="tab"]')][1]!
  await press(tab)
}

describe('容量の単位変換', () => {
  it.each([
    [1, { value: 1, unit: 'B' }],
    [1536 * 1024 ** 2, { value: 1.5, unit: 'GB' }],
    [5 * GB, { value: 5, unit: 'GB' }],
    [1024 * GB, { value: 1, unit: 'TB' }],
    [1234567, { value: 1205.632, unit: 'KB' }],
    [1023, { value: 1023, unit: 'B' }],
    // 1.1 GB と入力して保存した値。丸めても同じバイト数に戻る単位なら、その単位で出す
    [1181116006, { value: 1.1, unit: 'GB' }],
  ] as const)('%i バイトは同じバイト数に戻せる最大の単位になる', (bytes, expected) => {
    expect(toCapacity(bytes)).toEqual(expected)
    expect(fromCapacity(toCapacity(bytes))).toBe(bytes)
  })
})

describe('運営のストレージプラン画面', () => {
  beforeEach(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
    api.getStoragePlans.mockReset().mockResolvedValue({ data: [plan()] })
    api.updateStoragePlan.mockReset().mockResolvedValue({ data: plan() })
    api.getStorageUsage.mockReset().mockResolvedValue(page([]))
    for (const fn of Object.values(notice)) fn.mockReset()
    confirmAction.mockReset()
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = undefined
  })

  it('一覧は名前・対象種別・無料枠・既定を出し、作成・削除・料金の操作は無い', async () => {
    await mount()
    const text = wrapper!.text()
    for (const expected of ['フリー', 'チーム', '5 GB', '既定']) expect(text).toContain(expected)
    for (const removed of ['新規作成', '月額', '年額', '超過単価']) expect(text).not.toContain(removed)
    expect(wrapper!.find('.pi-trash').exists()).toBe(false)
    expect(wrapper!.find('.pi-plus').exists()).toBe(false)
  })

  it('名前だけを変えて保存すると、確認なしで元のバイト数のまま送る', async () => {
    const includedBytes = 5 * GB + 1
    api.getStoragePlans.mockResolvedValue({ data: [plan({ includedBytes })] })
    await mount()
    await openEdit()
    await input('plan-name', '  フリー改  ')
    await press(find('plan-submit'))
    expect(confirmAction).not.toHaveBeenCalled()
    expect(api.updateStoragePlan).toHaveBeenCalledWith(1, {
      name: 'フリー改', includedBytes, expectedName: 'フリー', expectedIncludedBytes: includedBytes,
    })
    expect(notice.success).toHaveBeenCalledWith('プランを更新しました')
  })

  it.each([
    ['2', 2 * GB, true],
    ['10', 10 * GB, false],
  ] as const)('容量を %s GB に変えると確認してから送る（減らす場合はアップロードできなくなる旨を添える）', async (value, bytes, decrease) => {
    await mount()
    await openEdit()
    await input('plan-capacity', value)
    await press(find('plan-submit'))
    expect(api.updateStoragePlan).not.toHaveBeenCalled()
    const options = confirmAction.mock.calls[0]![0]
    expect(options.message).toContain('全員にすぐ反映されます')
    expect(options.message).toContain('5 GB')
    expect(options.message).toContain(`${value} GB`)
    expect(options.message.includes('新しいアップロードができなくなります')).toBe(decrease)
    await options.onAccept()
    await flushPromises()
    expect(api.updateStoragePlan).toHaveBeenCalledWith(1, {
      name: 'フリー', includedBytes: bytes, expectedName: 'フリー', expectedIncludedBytes: 5 * GB,
    })
  })

  it('名前が空白だけのときは保存できない', async () => {
    await mount()
    await openEdit()
    await input('plan-name', '　 ')
    expect((find('plan-submit') as HTMLButtonElement).disabled).toBe(true)
  })

  it('保存に失敗したら知らせて、ダイアログは閉じない', async () => {
    api.updateStoragePlan.mockRejectedValue(new Error('x'))
    await mount()
    await openEdit()
    await press(find('plan-submit'))
    expect(notice.error).toHaveBeenCalledWith('更新に失敗しました')
    expect(dialog().textContent).toContain('プランを編集')
  })

  it('他の人が先に変えていたら（409）、その旨を出して一覧を取り直す', async () => {
    api.updateStoragePlan.mockRejectedValue({ response: { status: 409 } })
    await mount()
    api.getStoragePlans.mockResolvedValue({ data: [plan({ includedBytes: 9 * GB })] })
    await openEdit()
    await press(find('plan-submit'))
    expect(notice.error).toHaveBeenCalledWith('他の人がこのプランを変更しました。最新の内容を確認してからやり直してください')
    expect(wrapper!.text()).toContain('9 GB')
  })

  it('使用状況の種別は、開いた直後から「すべて」と出る', async () => {
    await mount()
    await openUsageTab()
    expect(find('usage-scope')!.textContent).toContain('すべて')
  })

  it('一覧の取得に失敗したら、空ではなくエラーを出して再試行できる', async () => {
    api.getStoragePlans.mockRejectedValueOnce(new Error('x'))
    await mount()
    expect(find('storage-plans-error')).not.toBeNull()
    expect(wrapper!.text()).not.toContain('プランがありません')
    await press(find('storage-plans-error-retry'))
    expect(find('storage-plans-error')).toBeNull()
    expect(wrapper!.text()).toContain('フリー')
  })

  it('プランが 0 件ならその旨を出す', async () => {
    api.getStoragePlans.mockResolvedValue({ data: [] })
    await mount()
    expect(wrapper!.text()).toContain('プランがありません')
  })

  it('使用状況は対象の名前と使用率を出し、個人と削除済みは ID で示す', async () => {
    api.getStorageUsage.mockResolvedValue(page([
      usage(),
      usage({ scopeType: 'PERSONAL', scopeId: 77, scopeName: null, usagePercent: 150 }),
      usage({ scopeType: 'ORGANIZATION', scopeId: 88, scopeName: null, usagePercent: 1 }),
    ]))
    await mount()
    await openUsageTab()
    const text = document.body.textContent!
    for (const expected of ['サッカー部', '個人', 'ID 77', '削除済み（ID 88）', '20.0%', '150.0%']) {
      expect(text).toContain(expected)
    }
    expect(text).not.toContain('削除済み（ID 77）')
    expect(api.getStorageUsage).toHaveBeenCalledWith({ overOnly: false, sort: 'USAGE_RATE', page: 0, size: 20 })
  })

  it('超過のみの絞り込みとページ送りを API へ渡す', async () => {
    api.getStorageUsage.mockResolvedValue(page([usage()], 45))
    await mount()
    await openUsageTab()
    await press(document.querySelector('.p-paginator-next'))
    expect(api.getStorageUsage).toHaveBeenLastCalledWith({ overOnly: false, sort: 'USAGE_RATE', page: 1, size: 20 })
    const overOnly = find('usage-over-only')!.querySelector('input')!
    await press(overOnly)
    expect(api.getStorageUsage).toHaveBeenLastCalledWith({ overOnly: true, sort: 'USAGE_RATE', page: 0, size: 20 })
  })

  it('使用状況の取得に失敗したらエラーを出し、0 件なら空の案内を出す', async () => {
    api.getStorageUsage.mockRejectedValueOnce(new Error('x'))
    await mount()
    await openUsageTab()
    expect(find('storage-usage-error')).not.toBeNull()
    expect(document.body.textContent).not.toContain('使用状況データがありません')
    await press(find('storage-usage-error-retry'))
    expect(find('storage-usage-error')).toBeNull()
    expect(document.body.textContent).toContain('使用状況データがありません')
  })
})
