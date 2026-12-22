import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { ref } from 'vue'
import CommitteeDetailPage from '~/pages/committees/[id]/index.vue'

/**
 * CMP-261126-1101 受け入れテスト（試練）: 委員会詳細の非委員向け縮小表示と、編集画面の開示項目。
 *
 * BE は非委員に「名前（＋id 等）＋委員会ごとに開示を選んだ項目」だけを返し、隠した項目はキーごと返さない。
 * FE は隠された項目を「—」で埋めず、欄ごと出さない。伝達履歴など委員向けの導線も出さない。
 * 委員長・副委員長は編集画面で4項目（状態・活動期間・目的タグ・説明文）の開示を選べる
 * （NAME_AND_PURPOSE では目的タグと説明文はオン固定）。
 *
 * 実装役への data-testid 契約:
 *   committee-detail-status / -period / -purpose-tag / -description … 詳細の各欄（値があるときだけ描画）
 *   committee-detail-distributions-link … 伝達履歴への導線（委員・管理者向け）
 *   committee-edit-open … 編集ダイアログを開くボタン（CHAIR / VICE_CHAIR）
 *   committee-edit-disclose-status / -period / -purpose-tag / -description … 編集ダイアログの4項目
 *   committee-edit-submit … 保存ボタン（updateCommittee(committeeId, body) を呼ぶ）
 *
 * 検証観点:
 *   CDD-001 非委員・名前だけ: 状態・期間・目的タグ・説明文の欄も「—」も出さない
 *   CDD-002 非委員: 伝達履歴リンク等の委員向け導線を出さない
 *   CDD-003 非委員・状態と期間だけ開示: その2欄だけ出す
 *   CDD-004（対照）委員: 全欄と伝達履歴リンクを出す
 *   CDD-005 委員長: 編集ダイアログの4項目が現在値で初期化され、変更が updateCommittee の本文に入る
 *   CDD-006 委員長・NAME_AND_PURPOSE: 編集ダイアログの目的タグ・説明文はオン固定
 *   CDD-007 一般委員には編集導線を出さない
 */

const getCommittee = vi.fn()
const listMembers = vi.fn()
const listInvitations = vi.fn()
const updateCommittee = vi.fn()
const notificationSuccess = vi.fn()

mockNuxtImport('useRoute', () => () => ({ params: { id: '1' } }))
mockNuxtImport('useCommitteeApi', () => () => ({
  getCommittee,
  listMembers,
  updateCommittee,
  transitionStatus: vi.fn(),
  removeMember: vi.fn(),
  leaveCommittee: vi.fn(),
}))
mockNuxtImport('useCommitteeInvitationApi', () => () => ({
  listInvitations,
  sendInvitations: vi.fn(),
  cancelInvitation: vi.fn(),
}))
mockNuxtImport('useNotification', () => () => ({ success: notificationSuccess, error: vi.fn(), warn: vi.fn(), info: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useDatetime', () => () => ({ userTimezone: ref('Asia/Tokyo') }))

/**
 * 非委員向けの縮小表示（BE が隠した項目はキーごと無い）。
 * 殿の決定: 縮小表示と全項目表示を FE が見分けられるよう、BE は両方に viewLevel（FULL / LIMITED）を返す。
 */
const nameOnlyView = { viewLevel: 'LIMITED', id: 1, organizationId: 100, name: '名前だけ委員会' }

function fullView(myRole: string | null, overrides: Record<string, unknown> = {}) {
  return {
    viewLevel: 'FULL',
    id: 1,
    organizationId: 100,
    name: '全項目委員会',
    description: '委員会の説明文',
    purposeTag: 'GOVERNANCE',
    startDate: '2026-04-01',
    endDate: '2027-03-31',
    status: 'ACTIVE',
    visibilityToOrg: 'NAME_ONLY',
    defaultConfirmationMode: 'OPTIONAL',
    defaultAnnouncementEnabled: true,
    defaultDistributionScope: 'COMMITTEE_ONLY',
    archivedAt: null,
    createdBy: 5,
    createdAt: '2026-01-01T00:00:00',
    updatedAt: '2026-01-02T00:00:00',
    discloseStatus: true,
    disclosePeriod: false,
    disclosePurposeTag: false,
    discloseDescription: true,
    myRole,
    ...overrides,
  }
}

async function flush() {
  for (let i = 0; i < 10; i++) await Promise.resolve()
  await new Promise((r) => setTimeout(r, 0))
}

async function mount(data: unknown) {
  getCommittee.mockResolvedValue({ data })
  const wrapper = await mountSuspended(CommitteeDetailPage)
  await flush()
  return wrapper
}

function checkbox(testid: string): HTMLInputElement {
  const el = document.body.querySelector(`[data-testid="${testid}"]`)
  expect(el, `${testid} が描画されている`).toBeTruthy()
  const input = el!.matches('input') ? (el as HTMLInputElement) : el!.querySelector('input')
  expect(input, `${testid} はチェックできる input を持つ`).toBeTruthy()
  return input as HTMLInputElement
}

async function openEdit(wrapper: Awaited<ReturnType<typeof mount>>) {
  const open = wrapper.find('[data-testid="committee-edit-open"]')
  expect(open.exists(), '編集ボタン').toBe(true)
  await open.trigger('click')
  await flush()
}

beforeAll(async () => {
  getCommittee.mockResolvedValue({ data: fullView('MEMBER') })
  listMembers.mockResolvedValue({ data: [] })
  listInvitations.mockResolvedValue({ data: [] })
  const warmup = await mountSuspended(CommitteeDetailPage)
  warmup.unmount()
})

beforeEach(() => {
  getCommittee.mockReset()
  listMembers.mockReset().mockResolvedValue({ data: [] })
  listInvitations.mockReset().mockResolvedValue({ data: [] })
  notificationSuccess.mockReset()
  updateCommittee.mockReset().mockImplementation(async (_id: number, body: Record<string, unknown>) => ({
    data: { ...fullView('CHAIR'), ...body },
  }))
  document.body.innerHTML = ''
})

describe('CMP-261126-1101 委員会詳細の縮小表示と開示設定（pages/committees/[id]/index.vue）', () => {
  it('CDD-001: 非委員・名前だけなら、状態・期間・目的タグ・説明文の欄も「—」も出さない', async () => {
    const wrapper = await mount(nameOnlyView)
    expect(wrapper.text()).toContain('名前だけ委員会')
    for (const id of ['status', 'period', 'purpose-tag', 'description']) {
      expect(wrapper.find(`[data-testid="committee-detail-${id}"]`).exists(), `${id} 欄を出さない`).toBe(false)
    }
    expect(wrapper.text()).not.toContain('—')
    expect(wrapper.text()).not.toContain('undefined')
    expect(wrapper.findAllComponents({ name: 'Tag' }), '状態タグを出さない').toHaveLength(0)
  })

  it('CDD-002: 非委員には伝達履歴リンク等の委員向け導線を出さない', async () => {
    const wrapper = await mount(nameOnlyView)
    expect(wrapper.find('[data-testid="committee-detail-distributions-link"]').exists()).toBe(false)
    expect(wrapper.find('a[href="/committees/1/distributions"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="committee-edit-open"]').exists()).toBe(false)
    expect(listMembers).not.toHaveBeenCalled()
  })

  it('CDD-003: 非委員・状態と期間だけ開示なら、その2欄だけ出す', async () => {
    const wrapper = await mount({ ...nameOnlyView, status: 'ACTIVE', startDate: '2026-04-01', endDate: '2027-03-31' })
    expect(wrapper.find('[data-testid="committee-detail-status"]').exists()).toBe(true)
    const period = wrapper.find('[data-testid="committee-detail-period"]')
    expect(period.exists()).toBe(true)
    expect(period.text()).toContain('2026/04/01')
    expect(period.text()).toContain('2027/03/31')
    expect(wrapper.find('[data-testid="committee-detail-purpose-tag"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="committee-detail-description"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="committee-detail-distributions-link"]').exists()).toBe(false)
  })

  it('CDD-003b: 期間は片方の日付だけのときその日付だけを出し、区切り「〜」も「—」も出さない', async () => {
    const startOnly = await mount({ ...nameOnlyView, startDate: '2026-04-01' })
    const startText = startOnly.find('[data-testid="committee-detail-period"]').text()
    expect(startText).toContain('2026/04/01')
    expect(startText).not.toContain('〜')
    expect(startText).not.toContain('—')
    startOnly.unmount()

    const endOnly = await mount({ ...nameOnlyView, endDate: '2027-03-31' })
    const endText = endOnly.find('[data-testid="committee-detail-period"]').text()
    expect(endText).toContain('2027/03/31')
    expect(endText).not.toContain('〜')
    expect(endText).not.toContain('—')
  })

  it('CDD-003c: 期間が両方あるときは区切りをロケールのキー（テスト環境は en の「to」）で挟む', async () => {
    const wrapper = await mount({ ...nameOnlyView, startDate: '2026-04-01', endDate: '2027-03-31' })
    expect(wrapper.find('[data-testid="committee-detail-period"]').text()).toContain('2026/04/01 to 2027/03/31')
  })

  it('CDD-004（対照）: 委員には全欄と伝達履歴リンクを出す', async () => {
    const wrapper = await mount(fullView('MEMBER'))
    for (const id of ['status', 'period', 'purpose-tag', 'description']) {
      expect(wrapper.find(`[data-testid="committee-detail-${id}"]`).exists(), `${id} 欄を出す`).toBe(true)
    }
    expect(wrapper.find('[data-testid="committee-detail-distributions-link"]').exists()).toBe(true)
  })

  it('CDD-005: 委員長の編集ダイアログは開示4項目を現在値で初期化し、変更を updateCommittee の本文に入れる', async () => {
    const wrapper = await mount(fullView('CHAIR'))
    await openEdit(wrapper)
    expect(checkbox('committee-edit-disclose-status').checked).toBe(true)
    expect(checkbox('committee-edit-disclose-period').checked).toBe(false)
    expect(checkbox('committee-edit-disclose-purpose-tag').checked).toBe(false)
    expect(checkbox('committee-edit-disclose-description').checked).toBe(true)
    for (const id of ['status', 'period', 'purpose-tag', 'description']) {
      expect(checkbox(`committee-edit-disclose-${id}`).disabled, `${id} は NAME_ONLY で選べる`).toBe(false)
    }

    checkbox('committee-edit-disclose-period').click()
    checkbox('committee-edit-disclose-status').click()
    await flush()
    ;(document.body.querySelector('[data-testid="committee-edit-submit"]') as HTMLButtonElement).click()
    await flush()

    expect(updateCommittee).toHaveBeenCalledTimes(1)
    expect(updateCommittee.mock.calls[0]![0]).toBe(1)
    expect(updateCommittee.mock.calls[0]![1]).toMatchObject({
      discloseStatus: false,
      disclosePeriod: true,
      disclosePurposeTag: false,
      discloseDescription: true,
    })
  })

  it('CDD-005b: 保存に成功したら専用の通知文言（committee.detail.edit_saved）を出す', async () => {
    const wrapper = await mount(fullView('CHAIR'))
    await openEdit(wrapper)
    ;(document.body.querySelector('[data-testid="committee-edit-submit"]') as HTMLButtonElement).click()
    await flush()
    expect(notificationSuccess).toHaveBeenCalledTimes(1)
    expect(notificationSuccess.mock.calls[0]![1]).toBe('Committee details updated')
  })

  it('CDD-006: NAME_AND_PURPOSE の委員会では編集ダイアログの目的タグ・説明文がオン固定', async () => {
    const wrapper = await mount(fullView('VICE_CHAIR', { visibilityToOrg: 'NAME_AND_PURPOSE' }))
    await openEdit(wrapper)
    for (const id of ['purpose-tag', 'description']) {
      const input = checkbox(`committee-edit-disclose-${id}`)
      expect(input.checked, `${id} は常にオン`).toBe(true)
      expect(input.disabled, `${id} は変更できない`).toBe(true)
    }
    expect(checkbox('committee-edit-disclose-status').disabled).toBe(false)
    expect(checkbox('committee-edit-disclose-period').disabled).toBe(false)
  })

  it('CDD-007: 一般委員には編集導線を出さない', async () => {
    const wrapper = await mount(fullView('MEMBER'))
    expect(wrapper.find('[data-testid="committee-edit-open"]').exists()).toBe(false)
  })
})
