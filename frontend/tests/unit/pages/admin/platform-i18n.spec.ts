import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import MaintenancePage from '~/pages/admin/maintenance.vue'
import OrganizationsPage from '~/pages/admin/organizations.vue'

/**
 * メンテナンス・組織の画面のうち、検証環境に跡が残る操作やデータが無い種別を実機で通せない部分の文言を確かめる
 * （CMP-260905-2214）。
 */
const { api, success } = vi.hoisted(() => ({
  api: {
    getMaintenanceSchedules: vi.fn(),
    createMaintenanceSchedule: vi.fn(),
    activateMaintenanceSchedule: vi.fn(),
    completeMaintenanceSchedule: vi.fn(),
    getMaintenanceMode: vi.fn(),
    getDashboardOrganizations: vi.fn(),
    freezeOrganization: vi.fn(),
    unfreezeOrganization: vi.fn(),
  },
  success: vi.fn(),
}))
mockNuxtImport('useSystemAdminApi', () => () => api)
// 「開始」の確認（CMP-261224-2207 AC-32）は、ここでは承諾して先へ進める
mockNuxtImport('useConfirm', () => () => ({ require: (options: { accept: () => void }) => options.accept() }))
mockNuxtImport('useNotification', () => () => ({ success, error: vi.fn(), info: vi.fn(), warn: vi.fn() }))

describe('管理画面（メンテナンス・組織）の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    const { $i18n } = useNuxtApp()
    await $i18n.setLocale('en')
    await $i18n.setLocale('ja')
  }, 60_000)

  beforeEach(async () => {
    vi.clearAllMocks()
    api.getMaintenanceMode.mockResolvedValue({ data: { mode: 'NORMAL' } })
    await useNuxtApp().$i18n.setLocale('ja')
  })

  it.each([
    ['ja', ['開始', '完了'], ['メンテナンスを開始しました', 'メンテナンスを完了しました']],
    ['en', ['Start', 'Complete'], ['Maintenance started', 'Maintenance completed']],
  ] as const)('%s: メンテナンスの開始と完了の通知が出る', async (locale, labels, notices) => {
    await useNuxtApp().$i18n.setLocale(locale)
    const base = { message: '', mode: 'READ_ONLY', startsAt: '2099-01-01T10:00:00', endsAt: '2099-01-01T12:00:00' }
    api.getMaintenanceSchedules.mockResolvedValue({
      data: [{ ...base, id: 1, title: 'A', status: 'SCHEDULED' }, { ...base, id: 2, title: 'B', status: 'ACTIVE' }],
    })
    const wrapper = await mountSuspended(MaintenancePage)
    await flushPromises()
    for (const label of labels) {
      await wrapper.findAll('button').find((b) => b.text() === label)!.trigger('click')
      await flushPromises()
    }
    expect(api.activateMaintenanceSchedule).toHaveBeenCalledWith(1)
    expect(api.completeMaintenanceSchedule).toHaveBeenCalledWith(2)
    expect(success.mock.calls.map(([message]) => message)).toEqual(notices)
  })

  // 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
  it('組織の種別・公開・状態が ja では従来どおりで、en へ切り替えると追従する', async () => {
    const types = ['SCHOOL', 'COMPANY', 'NPO', 'COMMUNITY', 'GOVERNMENT', 'OTHER']
    api.getDashboardOrganizations.mockResolvedValue({
      data: {
        content: types.map((orgType, i) => ({
          id: i + 1, name: `Org${i}`, orgType, visibility: i ? 'PUBLIC' : 'PRIVATE',
          archivedAt: i === 1 ? '2026-01-01T00:00:00' : null, deletedAt: i === 2 ? '2026-01-01T00:00:00' : null,
          createdAt: '2026-01-01T00:00:00',
        })),
        totalElements: types.length,
      },
    })
    const wrapper = await mountSuspended(OrganizationsPage)
    await flushPromises()
    const cells = () => wrapper.findAll('tbody tr').map((tr) => [1, 3, 4].map((i) => tr.findAll('td')[i]!.text()))
    expect(cells()).toEqual([
      ['学校', '非公開', '有効'], ['企業', '公開', '凍結中'], ['NPO', '公開', '削除済'],
      ['コミュニティ', '公開', '有効'], ['行政', '公開', '有効'], ['その他', '公開', '有効'],
    ])
    expect(wrapper.findAll('th').map((th) => th.text())).toContain('公開')

    await useNuxtApp().$i18n.setLocale('en')
    await flushPromises()
    expect(cells()).toEqual([
      ['School', 'Private', 'Active'], ['Company', 'Public', 'Frozen'], ['NPO', 'Public', 'Deleted'],
      ['Community', 'Public', 'Active'], ['Government', 'Public', 'Active'], ['Other', 'Public', 'Active'],
    ])
  }, 60_000)

  it.each([
    ['ja', ['凍結', '凍結解除'], ['組織を凍結しました', '組織の凍結を解除しました']],
    ['en', ['Freeze', 'Unfreeze'], ['Organization frozen', 'Organization unfrozen']],
  ] as const)('%s: 組織の凍結と解除の通知が出る', async (locale, labels, notices) => {
    await useNuxtApp().$i18n.setLocale(locale)
    const base = { orgType: 'NPO', visibility: 'PUBLIC', deletedAt: null, createdAt: '2026-01-01T00:00:00' }
    api.getDashboardOrganizations.mockResolvedValue({
      data: {
        content: [
          { ...base, id: 1, name: 'A', archivedAt: null },
          { ...base, id: 2, name: 'B', archivedAt: '2026-01-01T00:00:00' },
        ],
        totalElements: 2,
      },
    })
    const wrapper = await mountSuspended(OrganizationsPage)
    await flushPromises()
    for (const label of labels) {
      await wrapper.findAll('button').find((b) => b.text() === label)!.trigger('click')
      await flushPromises()
    }
    expect(api.freezeOrganization).toHaveBeenCalledWith(1)
    expect(api.unfreezeOrganization).toHaveBeenCalledWith(2)
    expect(success.mock.calls.map(([message]) => message)).toEqual(notices)
  })
})
