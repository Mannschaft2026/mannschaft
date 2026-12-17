import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { ref } from 'vue'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import EventDetailPanel from './EventDetailPanel.vue'

// 先行リリース A4-5 T6（AC-1e）: 試合は範囲外。
// 閉鎖・未取得・取得失敗では「この試合を記録」・組織選択・補足を描かず、組織解決・by-schedule・POST matches は 0 件。
// 開放中は既存試合ありなら作成 0 で既存の live へ、無ければ作成 1 で新しい live へ。
const h = vi.hoisted(() => ({
  open: null as unknown as { value: boolean },
  resolveContext: vi.fn(),
  resolveMatchBySchedule: vi.fn(),
  createMatch: vi.fn(),
  navigate: vi.fn(),
}))
mockNuxtImport('useExtendedScopeOpen', () => () => h.open)
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable: () => h.open.value }))
mockNuxtImport('useMatchOrgContext', () => () => ({ resolveContext: h.resolveContext }))
mockNuxtImport('useMatchApi', () => () => ({
  resolveMatchBySchedule: h.resolveMatchBySchedule,
  createMatch: h.createMatch,
}))
mockNuxtImport('navigateTo', () => h.navigate)
mockNuxtImport('useDatetime', () => () => ({
  formatDate: (v: string) => v,
  formatDateTime: (v: string) => v,
}))
mockNuxtImport('useScheduleApi', () => () => ({}))
mockNuxtImport('useNotification', () => () => ({ warn: vi.fn(), error: vi.fn(), success: vi.fn() }))
mockNuxtImport('useEventDelegationApi', () => () => ({ fetchDelegations: vi.fn() }))
registerEndpoint('/api/v1/me/teams', () => ({ data: [] }))

h.open = ref(false)

const RECORD_BUTTON = 'button[class*="min-h-11"]'

function event() {
  return {
    id: 7,
    title: '練習試合',
    description: null,
    location: '広場',
    startAt: '2026-10-17T12:00:00+09:00',
    endAt: '2026-10-17T13:00:00+09:00',
    allDay: false,
    status: 'PUBLISHED',
    categoryName: null,
    categoryColor: null,
    createdBy: { displayName: 'A' },
    attendanceRequired: false,
    myAttendance: null,
    attendanceStats: null,
    organizationId: null as number | null,
  }
}

async function mountPanel(organizationId: number | null = null) {
  const ev = event()
  ev.organizationId = organizationId
  const wrapper = await mountSuspended(EventDetailPanel, {
    props: { event: ev, scopeType: 'team', scopeId: 'team-a', canEdit: false, skipDelegations: true },
    global: { stubs: { ScheduleTargetAudience: true } },
  })
  await flushPromises()
  return wrapper
}

function hasRecordUi(wrapper: Awaited<ReturnType<typeof mountPanel>>): boolean {
  return wrapper.text().includes('この試合を記録') || wrapper.find(RECORD_BUTTON).exists()
}

beforeEach(() => {
  h.open.value = false
  h.resolveContext.mockReset().mockResolvedValue({
    orgId: 5,
    orgInvalid: false,
    teamId: 12,
    organizations: [{ id: 5, slug: 'o', name: '組織' }],
  })
  h.resolveMatchBySchedule.mockReset().mockResolvedValue(null)
  h.createMatch.mockReset().mockResolvedValue({ id: 'm-new' })
  h.navigate.mockReset().mockResolvedValue(undefined)
})

describe('EventDetailPanel の試合記録の閉鎖（AC-1e）', () => {
  it.each([
    ['組織なし', null],
    ['組織あり', 5],
  ])('閉鎖・未取得・取得失敗（open=false, %s）では記録 UI を描かず、組織解決・by-schedule・作成が 0 件', async (_label, orgId) => {
    const wrapper = await mountPanel(orgId)
    expect(wrapper.find('[data-testid="match-record-section"]').exists()).toBe(false)
    expect(hasRecordUi(wrapper)).toBe(false)
    expect(h.resolveContext).toHaveBeenCalledTimes(0)
    expect(h.resolveMatchBySchedule).toHaveBeenCalledTimes(0)
    expect(h.createMatch).toHaveBeenCalledTimes(0)
  })

  it('開放中は記録 UI を描き、既存試合があれば作成 0 で既存の live へ', async () => {
    h.open.value = true
    h.resolveMatchBySchedule.mockResolvedValue({ id: 'm-old' })
    const wrapper = await mountPanel(5)
    expect(wrapper.find('[data-testid="match-record-section"]').exists()).toBe(true)
    await wrapper.get('[data-testid="match-record-section"] button').trigger('click')
    await flushPromises()
    expect(h.resolveMatchBySchedule).toHaveBeenCalledTimes(1)
    expect(h.createMatch).toHaveBeenCalledTimes(0)
    expect(h.navigate).toHaveBeenCalledWith(
      expect.objectContaining({ path: '/teams/team-a/matches/m-old/live' }),
    )
  })

  it('開放中は既存試合が無ければ作成 1 で新しい live へ', async () => {
    h.open.value = true
    const wrapper = await mountPanel(5)
    await wrapper.get('[data-testid="match-record-section"] button').trigger('click')
    await flushPromises()
    expect(h.createMatch).toHaveBeenCalledTimes(1)
    expect(h.navigate).toHaveBeenCalledWith(
      expect.objectContaining({ path: '/teams/team-a/matches/m-new/live' }),
    )
  })
})

describe('EventDetailPanel の試合記録の状態遷移（AC-1k）', () => {
  it('未取得→開放で組織解決を 1 回だけ始め、記録 UI を描く。開放→閉鎖で消す', async () => {
    const wrapper = await mountPanel()
    expect(h.resolveContext).toHaveBeenCalledTimes(0)
    h.open.value = true
    await flushPromises()
    expect(h.resolveContext).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="match-record-section"]').exists()).toBe(true)
    h.open.value = false
    await flushPromises()
    expect(wrapper.find('[data-testid="match-record-section"]').exists()).toBe(false)
    expect(h.resolveContext).toHaveBeenCalledTimes(1)
  })

  it('組織解決の await 中に閉鎖へ変わったら、旧結果で照会・作成・遷移へ進まない', async () => {
    h.open.value = true
    const wrapper = await mountPanel(5)
    let release: (v: unknown) => void = () => {}
    h.resolveContext.mockReset().mockReturnValue(new Promise((r) => { release = r }))
    await wrapper.get('[data-testid="match-record-section"] button').trigger('click')
    await flushPromises()
    h.open.value = false
    await flushPromises()
    release({ orgId: 5, orgInvalid: false, teamId: 12, organizations: [{ id: 5, slug: 'o', name: '組織' }] })
    await flushPromises()
    expect(h.resolveMatchBySchedule).toHaveBeenCalledTimes(0)
    expect(h.createMatch).toHaveBeenCalledTimes(0)
    expect(h.navigate).toHaveBeenCalledTimes(0)
  })

  it('既存試合照会の await 中に閉鎖へ変わったら、作成・遷移へ進まない', async () => {
    h.open.value = true
    const wrapper = await mountPanel(5)
    let release: (v: unknown) => void = () => {}
    h.resolveMatchBySchedule.mockReset().mockReturnValue(new Promise((r) => { release = r }))
    await wrapper.get('[data-testid="match-record-section"] button').trigger('click')
    await flushPromises()
    expect(h.resolveMatchBySchedule).toHaveBeenCalledTimes(1)
    h.open.value = false
    await flushPromises()
    release({ id: 'm-old' })
    await flushPromises()
    expect(h.createMatch).toHaveBeenCalledTimes(0)
    expect(h.navigate).toHaveBeenCalledTimes(0)
  })

  it('未取得→閉鎖確定のままなら 0 件のまま', async () => {
    await mountPanel()
    h.open.value = false
    await flushPromises()
    expect(h.resolveContext).toHaveBeenCalledTimes(0)
    expect(h.resolveMatchBySchedule).toHaveBeenCalledTimes(0)
  })
})
