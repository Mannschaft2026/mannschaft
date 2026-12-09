/**
 * F06.4.1 PR-4: チームの頑張りの共有履歴 `/teams/{slug}/effort-records`。
 * E24 チームの可否は useTeamAccessGate（存在しない slug・非所属・他テナントは共通の「見つかりません」、通信失敗はエラー+再試行）/ E12 一覧・0件・絞り込み / E25 詳細 404 の画面内表示 /
 * 管理者非表示（ADMIN・DEPUTY_ADMIN だけ）/ 権限なし（403）。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import EffortRecordsPage from '~/pages/teams/[slug]/effort-records.vue'

vi.setConfig({ testTimeout: 120000, hookTimeout: 120000 })

const m = await vi.hoisted(async () => {
  const { ref } = await import('vue')
  return {
  getTeam: vi.fn(),
  resolveSlug: vi.fn(),
  listTeamRecords: vi.fn(),
  getTeamRecord: vi.fn(),
  moderate: vi.fn(),
  listTeamDefinitions: vi.fn(),
  showError: vi.fn(),
  confirmRequire: vi.fn(),
  isAdminOrDeputy: ref(false),
  canManageScope: ref(false),
  markIfDenied: vi.fn(),
  }
})
mockNuxtImport('useTeamApi', () => () => ({ getTeam: m.getTeam }))
mockNuxtImport('useSlugRedirect', () => () => ({ resolveSlug: m.resolveSlug }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useEffortShareApi', () => () => ({
  listTeamRecords: m.listTeamRecords,
  getTeamRecord: m.getTeamRecord,
  moderate: m.moderate,
  listTeamDefinitions: m.listTeamDefinitions,
}))
mockNuxtImport('showError', () => m.showError)
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'tigers' }, path: '/teams/tigers/effort-records', query: {} }))
mockNuxtImport('useConfirm', () => () => ({ require: m.confirmRequire }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: m.markIfDenied }))
mockNuxtImport('useRoleAccess', () => () => ({ isAdminOrDeputy: m.isAdminOrDeputy, canManageScope: m.canManageScope, loadPermissions: vi.fn() }))

const httpError = (status: number) => Object.assign(new Error(`HTTP ${status}`), { status, data: { error: {} } })
const share = (id: string) => ({
  id, version: 2, teamId: 7, author: { userId: 3, displayName: '山田' },
  recordedOn: '2026-11-24', templateName: '週次報告',
  fields: [{ fieldKey: 'f1', label: '勉強時間', displayValue: '30 分', value: '30.00' }],
  interactions: {},
})
const page = (data: unknown[], hasNext = false) => ({ data, meta: { hasNext, nextCursor: hasNext ? 'c1' : null, limit: 20 } })

async function mountPage() {
  const w = await mountSuspended(EffortRecordsPage, { route: '/teams/tigers/effort-records' })
  await flushPromises()
  return w
}

describe('/teams/{slug}/effort-records', () => {
  beforeEach(() => {
    Object.values(m).forEach((fn) => { if (typeof fn === 'function' && 'mockReset' in fn) fn.mockReset() })
    m.isAdminOrDeputy.value = false
    m.canManageScope.value = false
    m.getTeam.mockResolvedValue({ data: { id: 'tigers', slug: 'tigers', numericId: 7 } })
    m.resolveSlug.mockResolvedValue(null)
    m.listTeamDefinitions.mockResolvedValue({ data: [{ definitionUuid: 'd1', templateName: '週次報告', isRetired: false }] })
    m.listTeamRecords.mockResolvedValue(page([share('s1')]))
  })

  it('所属者には共有カードを表示し、反応・コメントなどの操作列は出さない', async () => {
    const w = await mountPage()
    expect(m.getTeam).toHaveBeenCalledWith('tigers')
    expect(m.listTeamRecords).toHaveBeenCalledWith(7, expect.objectContaining({ limit: 20 }))
    const card = w.find('[data-testid="effort-team-card-s1"]')
    expect(card.text()).toContain('山田')
    expect(card.text()).toContain('30 分')
    expect(card.find('[data-testid="team-timeline-like"]').exists()).toBe(false)
    expect(card.find('[data-testid="team-timeline-reply-btn"]').exists()).toBe(false)
  })

  it('チーム詳細の取得が失敗（通信障害）したら見つかりませんにせずエラーと再試行を出し、再試行で復帰する', async () => {
    m.getTeam.mockRejectedValueOnce(httpError(500)).mockResolvedValueOnce({ data: { id: 'tigers', slug: 'tigers', numericId: 7 } })
    const w = await mountPage()
    expect(w.find('[data-testid="effort-team-resolve-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(m.listTeamRecords).not.toHaveBeenCalled()
    await w.find('[data-testid="effort-team-resolve-error"] button').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-team-card-s1"]').exists()).toBe(true)
  })

  it.each([
    ['存在しない slug（404・移転先なし）', 404],
    ['非公開チームの非所属・他テナント（403）', 403],
  ])('%s はゲートの共通表示（見つかりません）にし、本文の API は呼ばない', async (_name, status) => {
    m.getTeam.mockRejectedValue(httpError(status))
    const w = await mountPage()
    expect(w.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-team-filters"]').exists()).toBe(false)
    expect(m.listTeamRecords).not.toHaveBeenCalled()
    expect(m.listTeamDefinitions).not.toHaveBeenCalled()
    expect(m.showError).not.toHaveBeenCalled()
  })

  it('チーム詳細は見えるが共有履歴が 403（公開チームの非所属）なら、主取得の拒否として共通の「見つかりません」に寄せる', async () => {
    m.listTeamRecords.mockRejectedValue(httpError(403))
    m.markIfDenied.mockReturnValue(true)
    await mountPage()
    expect(m.markIfDenied).toHaveBeenCalledTimes(1)
  })

  it('共有が0件のときは空状態を出す（絞り込み中は別の文言）', async () => {
    m.listTeamRecords.mockResolvedValue(page([]))
    const w = await mountPage()
    expect(w.text()).toContain('No records have been shared yet')
    expect(w.find('[data-testid="effort-team-list"]').exists()).toBe(false)
  })

  it('一覧の取得失敗は空一覧にせずエラーと再試行を出す', async () => {
    m.listTeamRecords.mockRejectedValueOnce(httpError(503)).mockResolvedValueOnce(page([share('s1')]))
    const w = await mountPage()
    expect(w.find('[data-testid="effort-team-load-error"]').exists()).toBe(true)
    await w.find('[data-testid="effort-team-load-error"] button').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-team-card-s1"]').exists()).toBe(true)
  })

  it.each([403, 404])('履歴の主取得が %i なら共通の「見つかりません」に寄せ（markIfDenied）、エラー表示もトーストも出さない', async (status) => {
    m.markIfDenied.mockImplementation((e: { status?: number }) => e.status === 403 || e.status === 404)
    m.listTeamRecords.mockRejectedValue(httpError(status))
    const w = await mountPage()
    expect(m.markIfDenied).toHaveBeenCalledTimes(1)
    expect(w.find('[data-testid="effort-team-load-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-team-list"]').exists()).toBe(false)
  })

  it('次ページは cursor で続きを読み、重複は id で排除する', async () => {
    m.listTeamRecords.mockResolvedValueOnce(page([share('s1')], true)).mockResolvedValueOnce(page([share('s1'), share('s2')]))
    const w = await mountPage()
    await w.find('[data-testid="effort-team-more"]').trigger('click')
    await flushPromises()
    expect(m.listTeamRecords).toHaveBeenLastCalledWith(7, expect.objectContaining({ cursor: 'c1' }))
    expect(w.findAll('[data-testid^="effort-team-card-"]')).toHaveLength(2)
  })

  it('人で絞り込むと user_id を付けて取得し直す', async () => {
    const w = await mountPage()
    m.listTeamRecords.mockClear()
    await (w.findComponent('[data-testid="effort-filter-person"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 3)
    await flushPromises()
    expect(m.listTeamRecords).toHaveBeenLastCalledWith(7, expect.objectContaining({ userId: 3 }))
  })

  it('詳細が 404（取消・非表示・脱退で見えなくなった）なら画面内に「見つかりません」を出す', async () => {
    m.getTeamRecord.mockRejectedValue(httpError(404))
    const w = await mountPage()
    await w.find('[data-testid="effort-team-detail-s1"]').trigger('click')
    await flushPromises()
    expect(document.body.querySelector('[data-testid="effort-team-detail-notfound"]')?.textContent).toBe('This shared record was not found')
  })

  it('非表示ボタンは ADMIN・DEPUTY_ADMIN だけに出す。確認後に非表示 API を呼び一覧から消す', async () => {
    const member = await mountPage()
    expect(member.find('[data-testid="effort-team-moderate-s1"]').exists()).toBe(false)

    m.isAdminOrDeputy.value = true
    m.canManageScope.value = true
    m.confirmRequire.mockImplementation((o: { accept?: () => void }) => o.accept?.())
    m.moderate.mockResolvedValue({ data: { id: 's1', state: 'MODERATED', version: 3 } })
    m.listTeamRecords.mockReset().mockResolvedValueOnce(page([share('s1')])).mockResolvedValue(page([]))
    const admin = await mountPage()
    await admin.find('[data-testid="effort-team-moderate-s1"]').trigger('click')
    await flushPromises()
    expect(m.moderate).toHaveBeenCalledWith(7, 's1', 2, expect.stringMatching(/^[0-9a-f-]{36}$/))
    expect(admin.find('[data-testid="effort-team-card-s1"]').exists()).toBe(false)
  })

  it('対象チームでは一般メンバーの SYSTEM_ADMIN（isAdminOrDeputy=true・canManageScope=false）には非表示ボタンを出さない', async () => {
    m.isAdminOrDeputy.value = true
    m.canManageScope.value = false
    const w = await mountPage()
    expect(w.find('[data-testid="effort-team-moderate-s1"]').exists()).toBe(false)
  })

  it('非表示の再送（応答消失後の再試行）では同じ冪等キーを使い、成功後の別操作では新しいキーにする', async () => {
    m.canManageScope.value = true
    m.confirmRequire.mockImplementation((o: { accept?: () => void }) => o.accept?.())
    m.moderate.mockRejectedValueOnce(Object.assign(new Error('network'), { name: 'FetchError' }))
      .mockResolvedValueOnce({ data: { id: 's1', state: 'MODERATED', version: 3 } })
    m.listTeamRecords.mockResolvedValueOnce(page([share('s1'), share('s2')])).mockResolvedValue(page([share('s2')]))
    const w = await mountPage()
    await w.find('[data-testid="effort-team-moderate-s1"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="effort-team-moderate-s1"]').trigger('click')
    await flushPromises()
    expect(m.moderate).toHaveBeenCalledTimes(2)
    const k1 = m.moderate.mock.calls[0]![3]
    expect(m.moderate.mock.calls[1]![3]).toBe(k1)
    expect(w.find('[data-testid="effort-team-card-s1"]').exists()).toBe(false)

    m.moderate.mockResolvedValueOnce({ data: { id: 's2', state: 'MODERATED', version: 3 } })
    await w.find('[data-testid="effort-team-moderate-s2"]').trigger('click')
    await flushPromises()
    expect(m.moderate.mock.calls[2]![3]).not.toBe(k1)
  })

  it('絞り込みを続けて変えたとき、古い条件の遅れた応答で一覧・カーソルを上書きしない', async () => {
    const w = await mountPage()
    let resolveA: (v: unknown) => void = () => {}
    m.listTeamRecords.mockImplementationOnce(() => new Promise((r) => { resolveA = r }))
      .mockResolvedValueOnce(page([share('sB')]))
    const person = w.findComponent('[data-testid="effort-filter-person"]') as unknown as VueWrapper
    await person.vm.$emit('update:modelValue', 3)
    await person.vm.$emit('update:modelValue', 4)
    await flushPromises()
    resolveA(page([share('sA')], true))
    await flushPromises()
    expect(w.find('[data-testid="effort-team-card-sB"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-team-card-sA"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-team-more"]').exists()).toBe(false)
  })

  it('非表示の成功後は、非表示前に始まった一覧取得の応答でカードを復活させず、現在の条件で取り直す', async () => {
    m.canManageScope.value = true
    m.confirmRequire.mockImplementation((o: { accept?: () => void }) => o.accept?.())
    m.moderate.mockResolvedValue({ data: { id: 's1', state: 'MODERATED', version: 3 } })
    const w = await mountPage()
    let resolveOld: (v: unknown) => void = () => {}
    m.listTeamRecords.mockImplementationOnce(() => new Promise((r) => { resolveOld = r }))
      .mockResolvedValueOnce(page([share('s2')]))
    await (w.findComponent('[data-testid="effort-filter-template"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 'd1')
    await flushPromises()
    await w.find('[data-testid="effort-team-moderate-s1"]').trigger('click')
    await flushPromises()
    resolveOld(page([share('s1')]))
    await flushPromises()
    expect(w.find('[data-testid="effort-team-card-s1"]').exists()).toBe(false)
    expect(w.find('[data-testid="effort-team-card-s2"]').exists()).toBe(true)
    expect(m.listTeamRecords).toHaveBeenLastCalledWith(7, expect.objectContaining({ definitionUuid: 'd1', cursor: undefined }))
  })

  it('絞り込みを変えたら前の条件のカーソルを捨て、新条件の初回取得が失敗しても「もっと見る」を出さない', async () => {
    m.listTeamRecords.mockResolvedValueOnce(page([share('s1')], true)).mockRejectedValueOnce(httpError(503))
    const w = await mountPage()
    expect(w.find('[data-testid="effort-team-more"]').exists()).toBe(true)
    await (w.findComponent('[data-testid="effort-filter-person"]') as unknown as VueWrapper).vm.$emit('update:modelValue', 3)
    await flushPromises()
    expect(w.find('[data-testid="effort-team-load-error"]').exists()).toBe(true)
    expect(w.find('[data-testid="effort-team-more"]').exists()).toBe(false)
  })

  it('詳細は最後に開いた記録の応答だけを反映する（先に開いた記録の遅延 404 で上書きしない）', async () => {
    m.listTeamRecords.mockResolvedValue(page([share('sA'), share('sB')]))
    let rejectA: (e: unknown) => void = () => {}
    m.getTeamRecord.mockImplementationOnce(() => new Promise((_r, j) => { rejectA = j }))
      .mockResolvedValueOnce({ data: { ...share('sB'), author: { userId: 4, displayName: '佐藤' } } })
    const w = await mountPage()
    await w.find('[data-testid="effort-team-detail-sA"]').trigger('click')
    await flushPromises()
    await w.find('[data-testid="effort-team-detail-sB"]').trigger('click')
    await flushPromises()
    rejectA(httpError(404))
    await flushPromises()
    expect(document.body.querySelector('[data-testid="effort-team-detail-notfound"]')).toBeNull()
    expect(document.body.querySelector('[data-testid="effort-team-detail"]')?.textContent).toContain('佐藤')
  })

  it('匿名の共有（userId なし）は一覧に出すが、人の絞り込み候補には入れない', async () => {
    m.listTeamRecords.mockResolvedValue(page([share('s1'), { ...share('s9'), author: { userId: null, displayName: '退会者' } }]))
    const w = await mountPage()
    expect(w.find('[data-testid="effort-team-card-s9"]').exists()).toBe(true)
    const opts = ((w.findComponent('[data-testid="effort-filter-person"]') as unknown as VueWrapper).props() as { options: Array<{ value: number | null; label: string }> }).options
    expect(opts.map((o) => o.label)).toEqual(['Everyone', '山田'])
  })

  it('続きのカーソルがある空ページは「該当なし」にせず、続きを読める表示にする', async () => {
    m.listTeamRecords.mockResolvedValueOnce(page([], true)).mockResolvedValueOnce(page([share('s5')]))
    const w = await mountPage()
    expect(w.find('[data-testid="effort-team-continue"]').exists()).toBe(true)
    expect(w.text()).not.toContain('No records have been shared yet')
    await w.find('[data-testid="effort-team-more"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="effort-team-card-s5"]').exists()).toBe(true)
  })
})
