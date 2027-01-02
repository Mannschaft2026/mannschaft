import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ListingDetailPage from './[id].vue'

/**
 * 募集詳細の取得失敗時の表示（CMP-261217-1435）。白紙にせず、原因に応じた案内と一覧への導線を出す。
 */
const { getListing, listMyActiveParticipations, notifyError, routeParams } = vi.hoisted(() => ({
  routeParams: { id: '1' },
  getListing: vi.fn(),
  listMyActiveParticipations: vi.fn(),
  notifyError: vi.fn(),
}))
mockNuxtImport('useRecruitmentApi', () => () => ({
  getListing,
  listMyActiveParticipations,
  getDistributionTargets: vi.fn().mockResolvedValue({ data: [] }),
}))
mockNuxtImport('useNotification', () => () => ({ error: notifyError, success: vi.fn() }))
mockNuxtImport('useRoute', () => () => ({ params: routeParams, path: '/recruitment-listings/1', query: {} }))

const STATE = '[data-testid="recruitment-detail-load-error"]'
const RETRY = '[data-testid="recruitment-detail-load-error-retry"]'
const BACK = 'a[href="/recruitment-listings"]'

const listing = {
  id: 1, title: 'ttl-loaded', description: null, status: 'OPEN', participationType: 'INDIVIDUAL', scopeType: 'PERSONAL',
  startAt: '2026-10-05T15:30:00Z', endAt: '2026-10-05T17:30:00Z', applicationDeadline: '2026-10-04T15:30:00Z',
  capacity: 5, confirmedCount: 0, waitlistCount: 0, location: null, paymentEnabled: false, price: null,
  visibility: 'PUBLIC', createdBy: 999,
}

function httpError(statusCode: number, code?: string) {
  return Object.assign(new Error(`HTTP ${statusCode}`), {
    name: 'FetchError', statusCode, data: code ? { error: { code } } : undefined,
  })
}

async function mountPage() {
  const wrapper = await mountSuspended(ListingDetailPage)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  routeParams.id = '1'
  getListing.mockReset()
  notifyError.mockReset()
  listMyActiveParticipations.mockReset()
  listMyActiveParticipations.mockResolvedValue({ data: [] })
})

describe('募集詳細 取得失敗（CMP-261217-1435）', () => {
  it('404: 募集が見つからない旨と一覧への導線を出し、再読み込みは出さない', async () => {
    getListing.mockRejectedValue(httpError(404))
    const wrapper = await mountPage()
    const state = wrapper.find(STATE)
    expect(state.exists()).toBe(true)
    expect(state.text()).toContain(useNuxtApp().$i18n.t('recruitment.detail.notFound.title'))
    expect(state.text()).toContain(useNuxtApp().$i18n.t('recruitment.detail.notFound.message'))
    expect(useNuxtApp().$i18n.te('recruitment.detail.notFound.title')).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(false)
    expect(wrapper.find(BACK).exists()).toBe(true)
  })

  it('403: 権限がない旨と一覧への導線を出し、再読み込みは出さない', async () => {
    getListing.mockRejectedValue(httpError(403, 'COMMON_002'))
    const wrapper = await mountPage()
    expect(wrapper.find(STATE).text()).toContain(useNuxtApp().$i18n.t('loadErrorState.states.forbidden.title'))
    expect(wrapper.find(RETRY).exists()).toBe(false)
    expect(wrapper.find(BACK).exists()).toBe(true)
  })

  it('500: エラー表示・再読み込み・一覧への導線を出し、再読み込みで内容が出る', async () => {
    getListing.mockRejectedValueOnce(httpError(500)).mockResolvedValue({ data: listing })
    const wrapper = await mountPage()
    expect(wrapper.find(STATE).text()).toContain(useNuxtApp().$i18n.t('loadErrorState.states.server.title'))
    expect(wrapper.find(BACK).exists()).toBe(true)

    await wrapper.find(RETRY).trigger('click')
    await flushPromises()
    expect(getListing).toHaveBeenCalledTimes(2)
    expect(wrapper.find(STATE).exists()).toBe(false)
    expect(wrapper.find('h1').text()).toBe('ttl-loaded')
  })

  it('表示後の再取得が 404 になったら古い内容を消して見つからない表示にする', async () => {
    getListing.mockResolvedValueOnce({ data: listing }).mockRejectedValue(httpError(404))
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'RecruitmentApplicationButton' }).vm.$emit('applied')
    await flushPromises()
    expect(wrapper.find('h1').exists()).toBe(false)
    expect(wrapper.find(STATE).exists()).toBe(true)
  })

  it('表示後の再取得がそれ以外のエラー（400）のときは内容を残し、エラーを通知する', async () => {
    getListing.mockResolvedValueOnce({ data: listing }).mockRejectedValue(httpError(400, 'COMMON_001'))
    const wrapper = await mountPage()
    wrapper.findComponent({ name: 'RecruitmentApplicationButton' }).vm.$emit('applied')
    await flushPromises()
    expect(wrapper.find('h1').text()).toBe('ttl-loaded')
    expect(notifyError).toHaveBeenCalledTimes(1)
  })
})

describe('募集詳細 不正な id（CMP-261217-1435）', () => {
  it.each(['abc', '0', '-1', '1.5', '1e3', '0x1', ' ', '99999999999999999999'])(
    'id が "%s" のときは API を呼ばず、存在しない募集と同じ表示にする', async (id) => {
      routeParams.id = id
      getListing.mockRejectedValue(httpError(400, 'COMMON_001'))
      const wrapper = await mountPage()
      expect(getListing).not.toHaveBeenCalled()
      expect(listMyActiveParticipations).not.toHaveBeenCalled()
      const state = wrapper.find(STATE)
      expect(state.text()).toContain(useNuxtApp().$i18n.t('recruitment.detail.notFound.title'))
      expect(state.text()).toContain(useNuxtApp().$i18n.t('recruitment.detail.notFound.message'))
      expect(wrapper.find(RETRY).exists()).toBe(false)
      expect(wrapper.find(BACK).exists()).toBe(true)
    })

  it('正しい id への 400 は見つからない扱いにせず、従来どおり再試行付きのエラーにする', async () => {
    getListing.mockRejectedValue(httpError(400, 'COMMON_001'))
    const wrapper = await mountPage()
    expect(wrapper.find(STATE).text()).not.toContain(useNuxtApp().$i18n.t('recruitment.detail.notFound.title'))
    expect(wrapper.find(RETRY).exists()).toBe(true)
  })
})

const P_STATE = '[data-testid="recruitment-participation-load-error"]'
const P_RETRY = '[data-testid="recruitment-participation-load-error-retry"]'
const applyButton = (wrapper: Awaited<ReturnType<typeof mountPage>>) =>
  wrapper.findComponent({ name: 'RecruitmentApplicationButton' })

describe('募集詳細 参加状況の取得失敗（CMP-261217-1435）', () => {
  beforeEach(() => {
    getListing.mockResolvedValue({ data: listing })
  })

  it.each([403, 500])('%i: 未申込扱いにせず申込ボタンを隠し、募集本体と再読み込みを出す', async (status) => {
    listMyActiveParticipations.mockRejectedValue(httpError(status))
    const wrapper = await mountPage()
    expect(wrapper.find('h1').text()).toBe('ttl-loaded')
    expect(applyButton(wrapper).exists()).toBe(false)
    expect(useNuxtApp().$i18n.te('recruitment.detail.participationError.title')).toBe(true)
    expect(wrapper.find(P_STATE).text()).toContain(useNuxtApp().$i18n.t('recruitment.detail.participationError.title'))
    expect(wrapper.find(P_STATE).text()).toContain(useNuxtApp().$i18n.t('recruitment.detail.participationError.message'))
    expect(wrapper.find(P_RETRY).exists()).toBe(true)
  })

  it('再読み込みで参加状況が取れたら、申込済みの状態でボタンを出す', async () => {
    listMyActiveParticipations.mockRejectedValueOnce(httpError(500))
      .mockResolvedValue({ data: [{ id: 7, listingId: 1, status: 'APPLIED' }] })
    const wrapper = await mountPage()
    await wrapper.find(P_RETRY).trigger('click')
    await flushPromises()
    expect(wrapper.find(P_STATE).exists()).toBe(false)
    expect(applyButton(wrapper).props('myParticipantId')).toBe(7)
    expect(getListing).toHaveBeenCalledTimes(1)
  })

  it('取得が終わるまでは申込ボタンを出さない', async () => {
    listMyActiveParticipations.mockReturnValue(new Promise(() => {}))
    const wrapper = await mountPage()
    expect(wrapper.find('h1').text()).toBe('ttl-loaded')
    expect(applyButton(wrapper).exists()).toBe(false)
    expect(wrapper.find(P_STATE).exists()).toBe(false)
  })

  it('申込後の再取得で失敗したら申込ボタンを隠して読み込めなかった旨を出す', async () => {
    listMyActiveParticipations.mockResolvedValueOnce({ data: [] }).mockRejectedValue(httpError(500))
    const wrapper = await mountPage()
    applyButton(wrapper).vm.$emit('applied')
    await flushPromises()
    expect(applyButton(wrapper).exists()).toBe(false)
    expect(wrapper.find(P_STATE).exists()).toBe(true)
  })
})
