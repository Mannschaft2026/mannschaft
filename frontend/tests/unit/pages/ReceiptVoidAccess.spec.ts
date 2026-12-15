import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import Button from 'primevue/button'
import DataTable from 'primevue/datatable'
import Dialog from 'primevue/dialog'
import { useAuthStore } from '~/stores/useAuthStore'
import { useScopeStore } from '~/stores/useScopeStore'
import { useTeamStore } from '~/stores/useTeamStore'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import ReceiptsPage from '~/pages/admin/receipts.vue'
import type { ReceiptResponse } from '~/types/receipt'

// トーストの表示内容だけを観測する（通知の実体 useNotification はそのまま通す）。
const { toastAdd } = vi.hoisted(() => ({ toastAdd: vi.fn() }))
vi.mock('primevue/usetoast', () => ({ useToast: () => ({ add: toastAdd }) }))

// 通信境界だけをモックする。ページ、表示部品、scope/所属/本人のストアは本物を使う。
const receipt: ReceiptResponse = {
  id: 101, receiptNumber: 'R-101', status: 'ISSUED', recipientName: '受領者',
  recipientPostalCode: null, recipientAddress: null, issuerName: '発行者',
  issuerPostalCode: null, issuerAddress: null, issuerPhone: null,
  isQualifiedInvoice: false, invoiceRegistrationNumber: null, description: '会費',
  amount: 1100, taxRate: 10, taxAmount: 100, amountExclTax: 1000, lineItems: [],
  paymentMethodLabel: null, paymentDate: '2026-10-03', issuedAt: '2026-10-03T10:00:00',
  issuedBy: null, sealStamped: false, sealStampLogId: null, pdfStatus: null,
  pdfDownloadUrl: null, memberPaymentId: null, scheduleId: null, isVoided: false,
  voidedAt: null, voidedBy: null, voidedReason: null, warnings: [],
}
let pendingList: Promise<void> | null = null
let failList = false
// 実 API（ReceiptSummaryResponse）形状の行。指定時は status を持たない一覧を返す。
let summaryRows: Array<Record<string, unknown>> | null = null
// 実 API の総件数（ページャー用）。指定がなければ summaryRows の件数。
let summaryTotal: number | null = null
// 権限 API の応答を所属一覧のロールと切り離して差し替える（別セッションでの降格を表す）。
let permissionOverride: { roleName: string | null; permissions: string[]; scopeAdmin: boolean } | null = null
let pendingPermission: Promise<void> | null = null
// 権限 API を一時的に失敗させる（通信障害）。
let failPermission = false
// 承認 API の応答を保留する（連打の間に応答が返らない状況を作る）。
let pendingApprove: Promise<void> | null = null
const api = vi.fn(async (path: string, options?: { method?: string; body?: unknown }) => {
  if (path.startsWith('/api/v1/admin/receipts?') && !options?.method) {
    const wait = pendingList
    const failure = failList
    if (wait) await wait
    if (failure) throw { statusCode: 503 }
    if (summaryRows) {
      const total = summaryTotal ?? summaryRows.length
      return { data: summaryRows, meta: { total, page: 0, size: 20, totalPages: Math.ceil(total / 20) } }
    }
    const id = new URL(path, 'https://example.invalid').searchParams.get('scopeId') === '12' ? 101 : 202
    return { data: [{ ...receipt, id, receiptNumber: `R-${id}` }], meta: { total: 1, page: 0, size: 20, totalPages: 1 } }
  }
  if (path.includes('/void?')) return { data: { ...receipt, isVoided: true } }
  if (path.includes('/approve?') && options?.method === 'PATCH') {
    if (pendingApprove) await pendingApprove
    return { data: { ...receipt, id: Number(path.match(/receipts\/(\d+)\/approve/)?.[1]) } }
  }
  // CMP-261208-1107 の管理権限確認（/me/permissions）。所属ロールをそのまま返し、DEPUTY_ADMIN には
  // RECEIPT_MANAGE を委譲済みとする（委譲なしの扱いは receipts-manage-permission.spec.ts が持つ）。
  const permissions = path.match(/^\/api\/v1\/(teams|organizations)\/([^/]+)\/me\/permissions$/)
  if (permissions) {
    if (pendingPermission) await pendingPermission
    if (failPermission) throw { statusCode: 503 }
    if (permissionOverride) return { data: permissionOverride }
    const affiliations = permissions[1] === 'teams' ? useTeamStore().myTeams : useOrganizationStore().myOrganizations
    const role = affiliations.find(item => item.slug === permissions[2])?.role ?? null
    return { data: { roleName: role, permissions: role === 'DEPUTY_ADMIN' ? ['RECEIPT_MANAGE'] : [], scopeAdmin: role === 'ADMIN' } }
  }
  throw new Error(`Unexpected API: ${path}`)
})
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

async function mountPage() {
  const wrapper = await mountSuspended(ReceiptsPage, { global: { stubs: { teleport: true } } })
  await flushPromises()
  return wrapper
}

type PageWrapper = Awaited<ReturnType<typeof mountPage>>
function voidButtons(wrapper: PageWrapper) {
  return wrapper.findAllComponents(Button).filter(button => button.props('label') === 'receipt.list.action.void')
}
function voidDialog(wrapper: PageWrapper) {
  const dialog = wrapper.findAllComponents(Dialog).find(item => item.props('header') === 'receipt.list.dialog.voidTitle')
  if (!dialog) throw new Error('無効化ダイアログが見つからない')
  return dialog
}
function selectScope(type: 'team' | 'organization', role: string) {
  if (type === 'team') {
    useTeamStore().myTeams = [{ id: 12, slug: 'alpha', name: 'チームA', nickname1: null, iconUrl: null, role, template: 'OTHER', memberCount: 1 }]
    useScopeStore().setTeamScope(12, 'チームA')
  }
  else {
    useOrganizationStore().myOrganizations = [{ id: 7, slug: 'beta', name: '組織B', nickname1: null, iconUrl: null, role, orgType: 'OTHER', memberCount: 1 }]
    useScopeStore().setOrganizationScope(7, '組織B')
  }
}

beforeAll(async () => {
  const warmup = await mountPage()
  warmup.unmount()
})
beforeEach(() => {
  api.mockClear()
  toastAdd.mockClear()
  pendingList = null
  failList = false
  summaryRows = null
  permissionOverride = null
  pendingPermission = null
  failPermission = false
  pendingApprove = null
  summaryTotal = null
  useScopeStore().clear()
  useTeamStore().clear()
  useOrganizationStore().clear()
  useAuthStore().user = { id: 1, email: 'test@example.invalid', fullName: '利用者', profileImageUrl: null }
})

describe('CMP1017: 領収書無効化の表示と送信境界', () => {
  it.each(['team', 'organization'] as const)('%s の所属ADMINは理由を入力して当該scopeの領収書だけを無効化する', async (type) => {
    selectScope(type, 'ADMIN')
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(1)
    await voidButtons(wrapper)[0]!.trigger('click')
    await flushPromises()
    expect(voidDialog(wrapper).props('visible')).toBe(true)
    await voidDialog(wrapper).get('textarea').setValue('金額誤記')
    const submit = voidDialog(wrapper).findAllComponents(Button).find(button => button.props('label') === 'receipt.list.dialog.voidSubmit')
    if (!submit) throw new Error('無効化送信ボタンが見つからない')
    await submit.trigger('click')
    await flushPromises()
    expect(api.mock.calls.filter(([path]) => path.includes('/void?'))).toEqual([
      [`/api/v1/admin/receipts/${type === 'team' ? 101 : 202}/void?scopeType=${type === 'team' ? 'TEAM' : 'ORGANIZATION'}&scopeId=${type === 'team' ? 12 : 7}`, { method: 'POST', body: { reason: '金額誤記' } }],
    ])
    wrapper.unmount()
  })

  it.each(['DEPUTY_ADMIN', 'MEMBER', 'SYSTEM_ADMIN', 'UNKNOWN'])('%s には無効化操作を表示しない', async (role) => {
    selectScope('team', role)
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(0)
    expect(api.mock.calls.some(([path]) => path.includes('/void?'))).toBe(false)
    wrapper.unmount()
  })

  it('プラットフォームSYSの資格だけ（BE の権限応答が scopeAdmin=false・管理権限なし）なら一覧も無効化操作も出さない', async () => {
    selectScope('team', 'MEMBER')
    useAuthStore().user!.systemRole = 'SYSTEM_ADMIN'
    permissionOverride = { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: false }
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(0)
    expect(api.mock.calls.some(([path]) => path.startsWith('/api/v1/admin/receipts?'))).toBe(false)
    expect(api.mock.calls.some(([path]) => path.includes('/void?'))).toBe(false)
    wrapper.unmount()
  })

  it('プラットフォームSYSとscopeADMINの兼任は、BE の権限応答（scopeAdmin=true）どおり無効化操作を出す（BE も兼任 ADMIN の無効化を許可する）', async () => {
    selectScope('team', 'ADMIN')
    useAuthStore().user!.systemRole = 'SYSTEM_ADMIN'
    // BE の getRoleName は SYSTEM_ADMIN を最強ロールとして返すが、scopeAdmin はスコープの ADMIN 割当を直接見る
    permissionOverride = { roleName: 'SYSTEM_ADMIN', permissions: [], scopeAdmin: true }
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(1)
    wrapper.unmount()
  })

  it('未確定/個人scopeや所属一覧未確認では無効化操作を表示しない', async () => {
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(0)
    expect(api).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('権限の確認中は、所属一覧がADMINでも無効化操作を表示しない', async () => {
    selectScope('team', 'ADMIN')
    let finish: () => void = () => {}
    pendingPermission = new Promise<void>((resolve) => { finish = resolve })
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(0)
    expect(api.mock.calls.some(([path]) => path.startsWith('/api/v1/admin/receipts?'))).toBe(false)
    finish()
    await flushPromises()
    expect(voidButtons(wrapper)).toHaveLength(1)
    wrapper.unmount()
  })

  it.each(['team', 'organization'] as const)('%s: 所属一覧のキャッシュがADMINでも、権限応答が委譲DEPUTY_ADMIN（scopeAdmin=false）なら一覧は見せて無効化は出さない', async (type) => {
    summaryRows = [
      { recipientName: '宛名下書き', description: '会費', amount: 1100, isQualifiedInvoice: false, paymentDate: '2026-10-03', issuedAt: null, sealStamped: false, id: 1, receiptNumber: null, isVoided: false },
      { recipientName: '宛名発行済み', description: '会費', amount: 1100, isQualifiedInvoice: false, paymentDate: '2026-10-03', issuedAt: null, sealStamped: false, id: 2, receiptNumber: 'R-2', isVoided: false },
    ]
    selectScope(type, 'ADMIN')
    permissionOverride = { roleName: 'DEPUTY_ADMIN', permissions: ['RECEIPT_MANAGE'], scopeAdmin: false }
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('宛名発行済み')
    expect(voidButtons(wrapper)).toHaveLength(0)
    // 承認は委譲 DEPUTY_ADMIN にも許される（BE ReceiptManageAccessGuard と同じ）ので下書きの行には出す
    expect(wrapper.findAllComponents(Button).filter(button => button.props('label') === 'receipt.list.action.approve')).toHaveLength(1)
    expect(api.mock.calls.some(([path]) => path.includes('/void?'))).toBe(false)
    wrapper.unmount()
  })

  it('権限を失った直前のボタンイベントでもopenハンドラが無効化ダイアログを開かない', async () => {
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    const oldButton = voidButtons(wrapper)[0]!
    // 権限の再確認の結果が届く前（別スコープへ移った直後）に古いボタンのクリックが届く
    permissionOverride = { roleName: 'DEPUTY_ADMIN', permissions: ['RECEIPT_MANAGE'], scopeAdmin: false }
    selectScope('organization', 'ADMIN')
    oldButton.vm.$emit('click')
    await flushPromises()
    expect(voidDialog(wrapper).props('visible')).toBe(false)
    wrapper.unmount()
  })

  it('ダイアログを開いた後に団体が変わっても旧領収書を新scopeで送信しない', async () => {
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    await voidButtons(wrapper)[0]!.trigger('click')
    await flushPromises()
    await voidDialog(wrapper).get('textarea').setValue('金額誤記')
    const submit = voidDialog(wrapper).findAllComponents(Button).find(button => button.props('label') === 'receipt.list.dialog.voidSubmit')
    if (!submit) throw new Error('無効化送信ボタンが見つからない')
    selectScope('organization', 'ADMIN')
    submit.vm.$emit('click')
    await flushPromises()
    expect(api.mock.calls.some(([path]) => path.includes('/void?'))).toBe(false)
    wrapper.unmount()
  })

  it('再取得中/失敗後の古い行では無効化を表示せず、成功した同scopeの一覧だけを使う', async () => {
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(1)
    let finish: () => void = () => {}
    pendingList = new Promise<void>((resolve) => { finish = resolve })
    failList = true
    wrapper.getComponent(DataTable).vm.$emit('page', { page: 0, rows: 20 })
    await flushPromises()
    expect(voidButtons(wrapper)).toHaveLength(0)
    finish()
    await flushPromises()
    expect(voidButtons(wrapper)).toHaveLength(0)
    wrapper.unmount()
  })

  it('同じ数値IDでもTEAMからORGへ切り替えれば一覧を取り直す', async () => {
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    useOrganizationStore().myOrganizations = [{ id: 12, slug: 'gamma', name: '組織C', nickname1: null, iconUrl: null, role: 'ADMIN', orgType: 'OTHER', memberCount: 1 }]
    useScopeStore().setOrganizationScope(12, '組織C')
    await flushPromises()
    expect(api.mock.calls.some(([path]) => path.includes('scopeType=ORGANIZATION&scopeId=12'))).toBe(true)
    wrapper.unmount()
  })

  it('旧団体Aの遅延一覧は、新団体Bの成功一覧と無効化対象を上書きしない', async () => {
    selectScope('team', 'ADMIN')
    let finish: () => void = () => {}
    pendingList = new Promise<void>((resolve) => { finish = resolve })
    const wrapper = await mountPage()
    expect(voidButtons(wrapper)).toHaveLength(0)
    pendingList = null
    selectScope('organization', 'ADMIN')
    await flushPromises()
    expect(wrapper.text()).toContain('R-202')
    finish()
    await flushPromises()
    expect(wrapper.text()).toContain('R-202')
    expect(wrapper.text()).not.toContain('R-101')
    expect(voidButtons(wrapper)).toHaveLength(1)
    wrapper.unmount()
  })
})

describe('CMP1017: 実 API 形状（status 無し）の行の状態表示と承認・無効化ボタン', () => {
  const base = { recipientName: '受領者', description: '会費', amount: 1100, isQualifiedInvoice: false, paymentDate: '2026-10-03', issuedAt: null, sealStamped: false }
  const rows = [
    { ...base, id: 1, receiptNumber: null, isVoided: false },
    { ...base, id: 2, receiptNumber: 'R-2', isVoided: false },
    { ...base, id: 3, receiptNumber: 'R-3', isVoided: true },
  ]

  // 行を受領番号（下書きは null なので id 1 の行は宛名ごと）で特定するため、宛名を行ごとに変える。
  const labelled = [
    { ...rows[0]!, recipientName: '宛名下書き' },
    { ...rows[1]!, recipientName: '宛名発行済み' },
    { ...rows[2]!, recipientName: '宛名無効化済み' },
  ]
  function rowOf(wrapper: PageWrapper, name: string) {
    const tr = wrapper.findAll('tbody tr').find(item => item.text().includes(name))
    if (!tr) throw new Error(`行が見つからない: ${name}`)
    return tr
  }
  function actions(wrapper: PageWrapper, name: string) {
    const tr = rowOf(wrapper, name)
    return {
      text: tr.text(),
      approve: tr.text().includes('receipt.list.action.approve'),
      void: tr.text().includes('receipt.list.action.void'),
    }
  }

  it('ADMIN: 下書きは承認・無効化、発行済みは無効化のみ、無効化済みはどちらも無し。状態ラベルも行ごとに確認', async () => {
    summaryRows = labelled
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    const draft = actions(wrapper, '宛名下書き')
    const issued = actions(wrapper, '宛名発行済み')
    const voided = actions(wrapper, '宛名無効化済み')
    expect(draft.text).toContain('receipt.list.status.DRAFT')
    expect([draft.approve, draft.void]).toEqual([true, true])
    expect(issued.text).toContain('receipt.list.status.ISSUED')
    expect([issued.approve, issued.void]).toEqual([false, true])
    expect(voided.text).toContain('receipt.list.status.VOIDED')
    expect([voided.approve, voided.void]).toEqual([false, false])
    wrapper.unmount()
  })

  it('DEPUTY_ADMIN: 下書きは承認のみ（BE と同じ規則）、発行済み・無効化済みは承認も無効化も無し', async () => {
    summaryRows = labelled
    selectScope('team', 'DEPUTY_ADMIN')
    const wrapper = await mountPage()
    const draft = actions(wrapper, '宛名下書き')
    const issued = actions(wrapper, '宛名発行済み')
    const voided = actions(wrapper, '宛名無効化済み')
    expect(draft.text).toContain('receipt.list.status.DRAFT')
    expect([draft.approve, draft.void]).toEqual([true, false])
    expect(issued.text).toContain('receipt.list.status.ISSUED')
    expect([issued.approve, issued.void]).toEqual([false, false])
    expect(voided.text).toContain('receipt.list.status.VOIDED')
    expect([voided.approve, voided.void]).toEqual([false, false])
    wrapper.unmount()
  })
})

describe('PR #3605 再検分: 承認の二重送信防止と一覧取得失敗からの再試行', () => {
  const draftRow = { recipientName: '宛名下書き', description: '会費', amount: 1100, isQualifiedInvoice: false, paymentDate: '2026-10-03', issuedAt: null, sealStamped: false, id: 1, receiptNumber: null, isVoided: false }
  const approveCalls = () => api.mock.calls.filter(([path, options]) => path.includes('/approve?') && options?.method === 'PATCH')
  const listCalls = () => api.mock.calls.filter(([path, options]) => path.startsWith('/api/v1/admin/receipts?') && !options?.method)

  it('応答前に同じ行の承認ボタンを連打しても承認 API は 1 回しか送らず、送信中はボタンを無効にする', async () => {
    summaryRows = [draftRow]
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    const approve = wrapper.findAllComponents(Button).find(button => button.props('label') === 'receipt.list.action.approve')
    if (!approve) throw new Error('承認ボタンが見つからない')
    let finish: () => void = () => {}
    pendingApprove = new Promise<void>((resolve) => { finish = resolve })
    approve.vm.$emit('click')
    await flushPromises()
    expect(approve.attributes()).toHaveProperty('disabled')
    expect(approve.props('loading')).toBe(true)
    // 無効化表示をすり抜けて届いたクリック（連打）もハンドラ側で弾く
    approve.vm.$emit('click')
    approve.vm.$emit('click')
    await flushPromises()
    expect(approveCalls()).toEqual([
      ['/api/v1/admin/receipts/1/approve?scopeType=TEAM&scopeId=12', { method: 'PATCH' }],
    ])
    finish()
    await flushPromises()
    expect(approveCalls()).toHaveLength(1)
    wrapper.unmount()
  })

  it('2 ページ目の取得に失敗したら空一覧ではなく DashboardErrorState を出し、再試行で同じページを取り直す', async () => {
    summaryRows = [draftRow]
    summaryTotal = 25
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(false)
    failList = true
    wrapper.getComponent(DataTable).vm.$emit('page', { page: 1, rows: 20 })
    await flushPromises()
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(true)
    // 空一覧（該当なし）として描かない
    expect(wrapper.text()).not.toContain('receipt.list.empty')
    expect(wrapper.findAllComponents(DataTable)).toHaveLength(0)

    failList = false
    const before = listCalls().length
    await wrapper.get('[data-testid="receipt-list-error-retry"]').trigger('click')
    await flushPromises()
    const retried = listCalls().slice(before)
    expect(retried).toHaveLength(1)
    expect(new URL(retried[0]![0], 'https://example.invalid').searchParams.get('page')).toBe('1')
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('宛名下書き')
    wrapper.unmount()
  })

  it('一覧エラーの再試行で権限取得も失敗したら再試行付きの権限エラーを出し、復旧後の再試行で一覧を出す（PR #3605 4回目検分 P2）', async () => {
    summaryRows = [draftRow]
    selectScope('team', 'ADMIN')
    failList = true
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(true)

    failPermission = true
    await wrapper.get('[data-testid="receipt-list-error-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="receipt-permission-error"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="receipt-permission-error-retry"]').exists()).toBe(true)
    // 権限がない扱いにはしない
    expect(wrapper.find('[data-testid="receipt-forbidden"]').exists()).toBe(false)

    failPermission = false
    failList = false
    const before = listCalls().length
    await wrapper.get('[data-testid="receipt-permission-error-retry"]').trigger('click')
    await flushPromises()
    expect(listCalls().slice(before)).toHaveLength(1)
    expect(wrapper.find('[data-testid="receipt-permission-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="receipt-list-error"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('宛名下書き')
    wrapper.unmount()
  })
})

describe('PR #3605 6回目検分 P3: 無効化対象が一覧から外れたらダイアログに反映する', () => {
  const row = (id: number, name: string) => ({ recipientName: name, description: '会費', amount: 1100, isQualifiedInvoice: false, paymentDate: '2026-10-03', issuedAt: '2026-10-03T10:00:00', sealStamped: false, id, receiptNumber: `R-${id}`, isVoided: false })

  it('理由入力済みのダイアログの対象行が一覧の再取得で外れたら、送信できるまま黙らず、ダイアログを閉じて理由を出す', async () => {
    summaryRows = [row(2, '宛名ページ境界')]
    summaryTotal = 21
    selectScope('team', 'ADMIN')
    const wrapper = await mountPage()
    await voidButtons(wrapper)[0]!.trigger('click')
    await flushPromises()
    await voidDialog(wrapper).get('textarea').setValue('金額誤記')
    const submit = voidDialog(wrapper).findAllComponents(Button).find(button => button.props('label') === 'receipt.list.dialog.voidSubmit')
    if (!submit) throw new Error('無効化送信ボタンが見つからない')
    expect(submit.attributes()).not.toHaveProperty('disabled')

    // 別の行の承認で発行日時が更新され、再取得した 1 ページ目から対象行が次ページへ押し出された
    summaryRows = [row(9, '宛名承認済み')]
    wrapper.getComponent(DataTable).vm.$emit('page', { page: 0, rows: 20 })
    await flushPromises()

    expect(voidDialog(wrapper).props('visible')).toBe(false)
    expect(toastAdd).toHaveBeenCalledWith(expect.objectContaining({ severity: 'warn', summary: 'receipt.list.toast.voidTargetGone' }))
    // 閉じる前に届いていた送信クリックも、同じ判定で弾いて API を呼ばない
    submit.vm.$emit('click')
    await flushPromises()
    expect(api.mock.calls.some(([path]) => path.includes('/void?'))).toBe(false)
    wrapper.unmount()
  })
})
