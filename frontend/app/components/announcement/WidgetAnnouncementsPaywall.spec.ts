// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h, ref } from 'vue'
import Widget from './WidgetAnnouncements.vue'
import { toAnnouncementItem } from '~/utils/announcementAdapter'

/**
 * CMP-261205-0005: ダッシュボードのお知らせウィジェットも、チームのお知らせページと同じ振り分けにする。
 * LOCKED（本文プレビュー対象外）は gate-check してロックのモーダル。gate-check の失敗は遷移させない（fail-closed）。
 */
const { api, push, toast, handleApiError, previewState, previewPaywall, previewItem } = vi.hoisted(() => ({
  api: vi.fn(), push: vi.fn(), toast: vi.fn(), handleApiError: vi.fn(),
  previewState: { value: 'CLOSED' }, previewPaywall: { value: null as unknown }, previewItem: { value: null as unknown },
}))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: vi.fn() }) }))
vi.mock('~/composables/useApi', () => ({ useApi: () => api }))
vi.mock('vue-router', () => ({ useRouter: () => ({ push }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
vi.mock('nuxt/app', () => ({ useNuxtApp: () => ({ $i18n: { t: (key: string) => key }, $toast: { add: toast } }) }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError }) }))
vi.mock('~/composables/useRoleAccess', () => ({ useRoleAccess: () => ({ isScopeAdmin: ref(false), roleName: ref(null), can: () => false, loadPermissions: () => Promise.resolve({ ok: true }) }) }))
vi.mock('~/composables/useAnnouncementPreview', async () => {
  const { ref: vueRef } = await import('vue')
  return { useAnnouncementPreview: () => ({
    state: vueRef(previewState.value), preview: vueRef(null), paywall: vueRef(previewPaywall.value),
    item: vueRef(previewItem.value), error: vueRef(null), trigger: vueRef(null),
    open: vi.fn(), close: vi.fn(), retry: vi.fn(), markDisplayed: vi.fn(),
  }) }
})

const Card = defineComponent({ template: '<div><slot name="header"/><slot /></div>' })
const Item = defineComponent({ props: ['item'], emits: ['click'], template: '<button :data-testid="`item-${item.id}`" @click="$emit(\'click\', item, $event.currentTarget)">{{ item.title }}</button>' })
const DialogStub = defineComponent({
  props: { visible: Boolean },
  setup(props, { slots }) { return () => (props.visible ? h('section', { 'data-testid': 'widget-paywall' }, slots.default?.()) : null) },
})
const PaywallLockStub = defineComponent({
  props: { gateResult: { type: Object, default: null }, scopeLink: { type: String, default: null }, scopeKind: { type: String, default: null } },
  setup(props) {
    return () => h('div', {
      'data-testid': 'paywall',
      'data-name': (props.gateResult as { requiredItems?: { name: string }[] } | null)?.requiredItems?.[0]?.name ?? '',
      'data-link': String(props.scopeLink),
      'data-kind': String(props.scopeKind),
    })
  },
})
const ModalStub = defineComponent({
  props: { state: String, paywall: { type: Object, default: null }, scopeLink: { type: String, default: null }, scopeKind: { type: String, default: null } },
  setup(props) {
    return () => h('div', { 'data-testid': 'detail-modal', 'data-link': String(props.scopeLink), 'data-kind': String(props.scopeKind) })
  },
})

let wrapper: VueWrapper | undefined
beforeEach(() => {
  vi.resetAllMocks()
  previewState.value = 'CLOSED'
  previewPaywall.value = null
  previewItem.value = null
  setActivePinia(createPinia())
})
afterEach(() => { wrapper?.unmount(); wrapper = undefined })

function raw(id: number, accessState: 'FULL' | 'LOCKED', sourceUrl: string | null, scopeId = 2,
  scopeType: 'TEAM' | 'ORGANIZATION' = 'TEAM') {
  return toAnnouncementItem({
    id, scopeType, scopeId, sourceType: 'TIMELINE_POST', sourceUrl, accessState,
    titleCache: `お知らせ${id}`, contentPreviewAvailable: false, isRead: false,
  })
}
function render(items = [raw(12, 'LOCKED', null), raw(13, 'FULL', '/timeline/13'), raw(14, 'LOCKED', '/timeline/14'), raw(15, 'LOCKED', null, 99)]) {
  wrapper = mount(Widget, {
    props: { scopeType: 'TEAM', scopeId: '2', scopeSlug: 'alpha', initialItems: items },
    global: { stubs: { DashboardWidgetCard: Card, AnnouncementItem: Item, Button: true, NuxtLink: true,
      PageLoading: true, DashboardErrorState: true, DashboardEmptyState: true,
      Dialog: DialogStub, PaywallLock: PaywallLockStub, AnnouncementDetailModal: ModalStub,
    } },
  })
  return wrapper
}
async function click(view: VueWrapper, id: number) {
  await view.get(`[data-testid="item-${id}"]`).trigger('click')
  await flushPromises()
}
const lockedGate = { data: { accessible: false, titleHidden: false, requiredItems: [{ paymentItemId: 5, name: '会費', faceAmount: 1000, satisfied: false, payable: false }] } }

describe('CMP-261205-0005: ウィジェットのロック表示', () => {
  it('タイムライン型の LOCKED をクリックすると gate-check してロックのモーダルを開く（このチームのページを案内）', async () => {
    api.mockResolvedValueOnce(lockedGate)
    const view = render()
    await click(view, 12)
    expect(api).toHaveBeenCalledWith('/api/v1/content-gates/check?contentType=ANNOUNCEMENT&contentId=12')
    const lock = view.get('[data-testid="paywall"]')
    expect(lock.attributes('data-name')).toBe('会費')
    expect(lock.attributes('data-link')).toBe('/teams/alpha')
    expect(lock.attributes('data-kind')).toBe('TEAM')
    expect(push).not.toHaveBeenCalled()
  })

  it('他スコープの LOCKED は案内リンクを出さない', async () => {
    api.mockResolvedValueOnce(lockedGate)
    const view = render()
    await click(view, 15)
    expect(view.get('[data-testid="paywall"]').attributes('data-link')).toBe('null')
  })

  it('FULL は gate-check を呼ばず、既読にしてから遷移する', async () => {
    api.mockResolvedValueOnce({})
    const view = render()
    await click(view, 13)
    expect(api).toHaveBeenCalledTimes(1)
    expect(String(api.mock.calls[0]?.[0])).toContain('/read')
    expect(push).toHaveBeenCalledWith('/timeline/13')
  })

  it('gate-check が 404 CONTENT_NOT_FOUND（PAYMENT_015）なら一覧から外し、親へ通知し、遷移しない', async () => {
    api.mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'PAYMENT_015' } } })
    const view = render()
    await click(view, 14)
    expect(view.find('[data-testid="item-14"]').exists()).toBe(false)
    expect(view.emitted('unavailable')).toEqual([[14]])
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ severity: 'warn', summary: 'announcement.no_longer_available' }))
    expect(push).not.toHaveBeenCalled()
    expect(view.find('[data-testid="widget-paywall"]').exists()).toBe(false)
  })

  it('チームのウィジェットに出る組織の告知は、gate-check が 404 でも一覧から外さず、ロック中で開けないことだけを知らせる', async () => {
    // 宛先チームの役割（委任資格）だけで出ている組織の告知は、gate-check がその資格を見ないので実在しても 404 になる
    api.mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'PAYMENT_015' } } })
    const view = render([raw(21, 'LOCKED', null, 7, 'ORGANIZATION'), raw(22, 'LOCKED', null)])
    await click(view, 21)
    expect(api).toHaveBeenCalledWith('/api/v1/content-gates/check?contentType=ANNOUNCEMENT&contentId=21')
    expect(view.find('[data-testid="item-21"]').exists()).toBe(true)
    expect(view.emitted('unavailable')).toBeUndefined()
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ severity: 'info', summary: 'announcement.preview.locked' }))
    expect(toast).not.toHaveBeenCalledWith(expect.objectContaining({ summary: 'announcement.no_longer_available' }))
    expect(push).not.toHaveBeenCalled()
    expect(view.find('[data-testid="widget-paywall"]').exists()).toBe(false)
  })

  it('組織の告知でも、組織のウィジェット（直属資格で出る）なら 404 は一覧から外す', async () => {
    api.mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'PAYMENT_015' } } })
    wrapper = mount(Widget, {
      props: { scopeType: 'ORGANIZATION', scopeId: '7', scopeSlug: 'org', initialItems: [raw(31, 'LOCKED', null, 7, 'ORGANIZATION')] },
      global: { stubs: { DashboardWidgetCard: Card, AnnouncementItem: Item, Button: true, NuxtLink: true,
        PageLoading: true, DashboardErrorState: true, DashboardEmptyState: true,
        Dialog: DialogStub, PaywallLock: PaywallLockStub, AnnouncementDetailModal: ModalStub,
      } },
    })
    await click(wrapper, 31)
    expect(wrapper.find('[data-testid="item-31"]').exists()).toBe(false)
    expect(wrapper.emitted('unavailable')).toEqual([[31]])
  })

  it('gate-check が 500 なら通知だけして遷移しない（fail-closed）', async () => {
    const failure = { statusCode: 500, data: { error: { code: 'COMMON_999' } } }
    api.mockRejectedValueOnce(failure)
    const view = render()
    await click(view, 14)
    expect(handleApiError).toHaveBeenCalledWith(failure)
    expect(view.find('[data-testid="item-14"]').exists()).toBe(true)
    expect(push).not.toHaveBeenCalled()
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('本文プレビューが LOCKED でロック表示があるとき、プレビューのモーダルにもこのチームのページを案内する', () => {
    previewState.value = 'LOCKED'
    previewPaywall.value = { accessible: false, titleHidden: false, requiredItems: [] }
    previewItem.value = { id: 12, scopeType: 'TEAM', scopeId: 2, title: 't', isRead: false }
    const view = render()
    const modal = view.get('[data-testid="detail-modal"]')
    expect(modal.attributes('data-link')).toBe('/teams/alpha')
    expect(modal.attributes('data-kind')).toBe('TEAM')
  })
})
