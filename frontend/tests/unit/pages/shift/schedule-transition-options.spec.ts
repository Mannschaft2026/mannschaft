import { computed } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import ShiftDetailPage from '~/pages/shift/[id]/index.vue'
import type { ShiftScheduleResponse, ShiftScheduleStatus } from '~/types/shift'

const getSchedule = vi.fn()
const updateSchedule = vi.fn()
const transitionStatus = vi.fn()
const deleteSchedule = vi.fn()
const listSlots = vi.fn()
const navigateTo = vi.fn()
const notifySuccess = vi.fn()
const handleApiError = vi.fn()
let role = 'ADMIN'
let acceptConfirm: (() => void | Promise<void>) | null = null
let lastConfirmOptions: { header?: string, message?: string } | null = null

const teamStore = {
  get myTeams() {
    return [{ id: 1, role }]
  },
  fetchMyTeams: vi.fn(async () => {}),
  fetchMyTeamsShared: async () => ({ ok: true }),
}

// 出し分けの判定本体は useShiftPermission（app/composables/useShiftPermission.spec.ts で真理値表を検証済み）。
// ここでは role が ADMIN / DEPUTY_ADMIN（MANAGE_SHIFTS 付き）のときだけ管理操作ができる利用者として振る舞わせる。
const canManageRole = () => ['ADMIN', 'DEPUTY_ADMIN'].includes(role)
mockNuxtImport('useShiftPermission', () => () => ({
  canManageShift: computed(() => canManageRole()),
  canViewShift: computed(() => canManageRole()),
  canViewHourlyRate: computed(() => canManageRole()),
  isDeputyWithoutManage: computed(() => false),
  isScopeAdmin: computed(() => role === 'ADMIN'),
  loadPermissions: async () => ({ ok: true }),
}))
mockNuxtImport('useRoute', () => () => ({ params: { id: '91' } }))
mockNuxtImport('useTeamStore', () => () => teamStore)
mockNuxtImport('useShiftApi', () => () => ({
  getSchedule,
  updateSchedule,
  transitionStatus,
  deleteSchedule,
}))
mockNuxtImport('useShiftSlotApi', () => () => ({ listSlots }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo'), formatDate: (iso: string) => iso }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError }))
mockNuxtImport('useNotification', () => () => ({ success: notifySuccess }))
mockNuxtImport('useConfirm', () => () => ({
  require: (options: { accept: () => void | Promise<void>, header?: string, message?: string }) => {
    acceptConfirm = options.accept
    lastConfirmOptions = { header: options.header, message: options.message }
  },
}))
mockNuxtImport('navigateTo', () => (...args: unknown[]) => navigateTo(...args))

// テスト環境の表示言語は en（locales/en/shift.json の shift.detail.backToCollecting*）。
// ロケール JSON を import すると i18n プラグインがメッセージ AST に変換するため、文言は直接照合する。
const detailText = {
  backToCollecting: 'Back to Collecting',
  backToCollectingConfirmHeader: 'Return to collecting preferences?',
}

const schedule: ShiftScheduleResponse = {
  id: 91,
  teamId: 1,
  content: { title: '遷移対象シフト', periodType: 'WEEKLY', note: null },
  period: { startDate: '2026-10-10', endDate: '2026-10-11', requestDeadline: null },
  status: { status: 'COLLECTING', publishedAt: null, publishedBy: null },
  audit: { createdBy: 3, createdAt: '2026-09-29T00:00:00', updatedAt: '2026-09-29T00:00:00' },
}

async function mountPage(status: ShiftScheduleStatus, publishedAt: string | null = null) {
  getSchedule.mockResolvedValue({ ...schedule, status: { status, publishedAt, publishedBy: publishedAt ? 3 : null } })
  listSlots.mockResolvedValue([])
  const wrapper = await mountSuspended(ShiftDetailPage)
  for (let i = 0; i < 5; i++) await Promise.resolve()
  return wrapper
}

beforeEach(() => {
  role = 'ADMIN'
  acceptConfirm = null
  lastConfirmOptions = null
  getSchedule.mockReset()
  updateSchedule.mockReset()
  transitionStatus.mockReset()
  deleteSchedule.mockReset()
  listSlots.mockReset()
  navigateTo.mockReset()
  notifySuccess.mockReset()
  handleApiError.mockReset()
  teamStore.fetchMyTeams.mockClear()
})

/**
 * CMP-260910-1812: 詳細画面の状態変更ボタンは BE の遷移表で許可された遷移だけを出す。
 * 後戻り（公開取消・希望収集への差し戻し）は確認ダイアログを経てから BE を呼ぶ。
 */
describe('シフト表詳細 — 状態変更ボタンは遷移表に従う', () => {
  function shownTargets(wrapper: Awaited<ReturnType<typeof mountPage>>): string[] {
    return wrapper.findAll('[data-testid^="shift-transition-"]')
      .map(b => b.attributes('data-testid')!.replace('shift-transition-', ''))
  }

  it.each([
    ['DRAFT', ['COLLECTING']],
    ['COLLECTING', ['ADJUSTING']],
    ['ADJUSTING', ['PUBLISHED', 'COLLECTING']],
    ['PUBLISHED', ['ARCHIVED', 'ADJUSTING']],
    ['ARCHIVED', []],
  ] as const)('%s では %j だけを出す', async (status, expected) => {
    const wrapper = await mountPage(status, status === 'PUBLISHED' || status === 'ARCHIVED' ? '2026-10-01T09:00:00' : null)
    expect(shownTargets(wrapper)).toEqual([...expected])
  })

  it('PUBLISHED では「COLLECTING へ戻す」ボタンを出さない（2段の後戻りは不可）', async () => {
    const wrapper = await mountPage('PUBLISHED', '2026-10-01T09:00:00')
    expect(wrapper.find('[data-testid="shift-transition-COLLECTING"]').exists()).toBe(false)
  })

  it('公開取消は確認後に ADJUSTING へ遷移する', async () => {
    transitionStatus.mockResolvedValue({ ...schedule, status: { status: 'ADJUSTING', publishedAt: '2026-10-01T09:00:00', publishedBy: 3 } })
    const wrapper = await mountPage('PUBLISHED', '2026-10-01T09:00:00')

    await wrapper.get('[data-testid="shift-transition-ADJUSTING"]').trigger('click')
    expect(transitionStatus).not.toHaveBeenCalled()
    expect(acceptConfirm).toBeTypeOf('function')

    await acceptConfirm?.()

    expect(transitionStatus).toHaveBeenCalledWith(91, 'ADJUSTING')
    expect(notifySuccess).toHaveBeenCalled()
  })

  it('調整中では「希望収集に戻す」ボタンを後戻りの見た目で出す', async () => {
    const wrapper = await mountPage('ADJUSTING')
    const button = wrapper.get('[data-testid="shift-transition-COLLECTING"]')
    expect(button.text()).toContain(detailText.backToCollecting)
  })

  it.each(['DRAFT', 'COLLECTING', 'PUBLISHED', 'ARCHIVED'] as const)(
    '%s では「希望収集に戻す」ボタンを出さない',
    async (status) => {
      const wrapper = await mountPage(status, status === 'PUBLISHED' || status === 'ARCHIVED' ? '2026-10-01T09:00:00' : null)
      // DRAFT の COLLECTING ボタンは前進（希望収集を開始）なので、差し戻しの文言ではない
      const labels = wrapper.findAll('[data-testid^="shift-transition-"]').map(b => b.text())
      expect(labels.some(label => label.includes(detailText.backToCollecting))).toBe(false)
    },
  )

  it('希望収集への差し戻しは、割当と提出済み希望が残る旨の確認を経て COLLECTING へ遷移する', async () => {
    transitionStatus.mockResolvedValue({ ...schedule, status: { status: 'COLLECTING', publishedAt: null, publishedBy: null } })
    const wrapper = await mountPage('ADJUSTING')

    await wrapper.get('[data-testid="shift-transition-COLLECTING"]').trigger('click')
    expect(transitionStatus).not.toHaveBeenCalled()
    expect(acceptConfirm).toBeTypeOf('function')
    expect(lastConfirmOptions?.header).toBe(detailText.backToCollectingConfirmHeader)
    expect(lastConfirmOptions?.message).toContain('submitted preferences will remain')

    await acceptConfirm?.()

    expect(transitionStatus).toHaveBeenCalledWith(91, 'COLLECTING')
    expect(notifySuccess).toHaveBeenCalled()
  })

  it('希望収集への差し戻しを取り消すと API を呼ばない', async () => {
    const wrapper = await mountPage('ADJUSTING')
    await wrapper.get('[data-testid="shift-transition-COLLECTING"]').trigger('click')
    // 確認ダイアログで accept を呼ばない（キャンセル）
    expect(transitionStatus).not.toHaveBeenCalled()
  })

  it('前進は確認なしでそのまま遷移する', async () => {
    transitionStatus.mockResolvedValue({ ...schedule, status: { status: 'ADJUSTING', publishedAt: null, publishedBy: null } })
    const wrapper = await mountPage('COLLECTING')

    await wrapper.get('[data-testid="shift-transition-ADJUSTING"]').trigger('click')

    expect(acceptConfirm).toBeNull()
    expect(transitionStatus).toHaveBeenCalledWith(91, 'ADJUSTING')
  })

  it('MEMBER には状態変更ボタンを出さない', async () => {
    role = 'MEMBER'
    const wrapper = await mountPage('PUBLISHED', '2026-10-01T09:00:00')
    expect(shownTargets(wrapper)).toEqual([])
  })
})
