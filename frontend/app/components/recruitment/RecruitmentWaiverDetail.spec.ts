import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import RecruitmentWaiverDetail from './RecruitmentWaiverDetail.vue'

const state = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => state.api)
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => value }))
const common = {
  operationId: '12345678-1234-1234-1234-123456789abc', createdAt: '2026-11-20T00:00:00Z',
  scopeType: 'TEAM', scopeId: 101, selectedCount: 1, outcome: 'CONTINUES',
  selectedNoShows: [{ noShowRecordId: 77, recordedAt: null }], reason: null, reasonErased: true,
}
beforeEach(() => { state.api.mockReset() })
describe('免除の本人・監査詳細', () => {
  it('本人には消去済み理由と確定時の結果を示し、内部識別子を表示しない', async () => {
    state.api.mockResolvedValue({ data: { ...common, penalties: [{ penaltyId: 919 }] } })
    const wrapper = await mountSuspended(RecruitmentWaiverDetail, { props: { endpoint: '/api/v1/notifications/recruitment-waivers/id', mode: 'target' }, global: { stubs: { PageHeader: true, LoadingBounce: true } } })
    await flushPromises()
    expect(wrapper.text()).toContain('recruitment.waiver.reasonErased')
    expect(wrapper.text()).toContain('recruitment.waiver.resultAtTime')
    expect(wrapper.text()).toContain('recruitment.waiver.dateUnavailable')
    expect(wrapper.text()).not.toContain('919')
    expect(wrapper.text()).not.toContain('101')
    expect(wrapper.text()).not.toContain('77')
  })
  it('SYSTEMの上限付き過去履歴3は3+と表示する', async () => {
    state.api.mockResolvedValue({ data: { ...common, actorUserId: 11, targetUserId: 12, actualLift: true, qualifyingRelease: true, repeatAlertRequested: false, priorQualifyingCount: 3, penalties: [] } })
    const wrapper = await mountSuspended(RecruitmentWaiverDetail, { props: { endpoint: '/api/v1/admin/audit-logs/recruitment-waivers/id', mode: 'system' }, global: { stubs: { PageHeader: true, LoadingBounce: true } } })
    await flushPromises()
    expect(wrapper.text()).toContain('3+')
  })
})


describe('詳細の欠落', () => {
  it.each([
    { ...common, reason: '非公開', reasonErased: undefined },
    { ...common, reason: null, reasonErased: false },
    { ...common, selectedNoShows: undefined },
  ])('必要な情報が欠落した場合はエラー表示し理由を出さない', async (data) => {
    state.api.mockResolvedValue({ data })
    const wrapper = await mountSuspended(RecruitmentWaiverDetail, { props: { endpoint: '/api/v1/notifications/recruitment-waivers/id', mode: 'target' }, global: { stubs: { PageHeader: true, LoadingBounce: true } } })
    await flushPromises()
    expect(wrapper.text()).toContain('recruitment.waiver.loadError')
    expect(wrapper.text()).not.toContain('非公開')
    expect(wrapper.text()).not.toContain('recruitment.waiver.reasonErased')
  })
})
