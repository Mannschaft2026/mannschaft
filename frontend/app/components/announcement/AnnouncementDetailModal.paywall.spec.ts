import { defineComponent, h } from 'vue'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import DetailModal from './AnnouncementDetailModal.vue'
import type { AnnouncementPreviewState } from '~/composables/useAnnouncementPreview'
import type { GateCheckResponse, RequiredPaymentItem } from '~/types/payment'

// 先行リリース A4-2: 導線の出し分け（閉鎖状態）はこの spec の関心外なので、常に出せる側に固定する。
mockNuxtImport('useRouteAvailability', () => () => ({
  isRouteAvailable: () => true,
  filterAvailable: <T>(items: readonly T[]) => [...items],
}))

/**
 * CMP-261205-0005: お知らせ本文プレビュー（ブログ型・掲示板型）が LOCKED のとき、モーダルに実物の PaywallLock を出す。
 * 項目名・金額・購入ボタン（subscribe へ遷移）／購入できない閲覧者には案内文とスコープのリンク。
 * ロック表示が無い（旧 BE）ときは従来の固定文言に戻る。本文・元 URL は DOM に出さない。
 */
const { navigate } = vi.hoisted(() => ({ navigate: vi.fn() }))
mockNuxtImport('useI18n', () => () => ({
  t: (key: string, params?: Record<string, unknown>) => (params?.name ? `${key}:${String(params.name)}` : key),
}))
mockNuxtImport('navigateTo', () => navigate)

const Dialog = defineComponent({
  props: { header: { type: String, default: '' } },
  setup(props, { slots }) {
    return () => h('section', [h('h2', props.header), slots.default?.(), slots.footer?.()])
  },
})
// PrimeVue Button のスタブ。PaywallLock の案内リンクは Button（as="router-link" + to）なので、to があればリンク（a）として描画する。
// PaywallLock 内の Button は data-testid（paywall-unlock / paywall-scope-link）が透過属性で上書きされるため、そちらで取得する。
const ButtonStub = defineComponent({
  props: { label: { type: String, default: '' }, to: { type: String, default: '' } },
  emits: ['click'],
  setup(props, { emit }) {
    return () => props.to
      ? h('a', { 'data-testid': 'link', href: props.to }, props.label)
      : h('button', { type: 'button', 'data-testid': 'btn', onClick: () => emit('click') }, props.label)
  },
})
const NuxtLinkStub = defineComponent({
  props: { to: { type: String, default: '' } },
  setup(props, { slots }) {
    return () => h('a', { 'data-testid': 'link', href: props.to }, slots.default?.())
  },
})

function item(overrides: Partial<RequiredPaymentItem> = {}): RequiredPaymentItem {
  return { paymentItemId: 5, name: '月会費', faceAmount: 1000, satisfied: false, payable: true, ...overrides }
}
function lock(items: RequiredPaymentItem[]): GateCheckResponse {
  return { accessible: false, titleHidden: false, requiredItems: items }
}

async function render(state: AnnouncementPreviewState, paywall: GateCheckResponse | null,
  scope: { scopeLink?: string | null; scopeKind?: 'TEAM' | 'ORGANIZATION' | null } = {}) {
  return mountSuspended(DetailModal, {
    props: { state, preview: null, itemTitle: 'お知らせの題', paywall, ...scope },
    global: { stubs: {
      Dialog, Button: ButtonStub, NuxtLink: NuxtLinkStub, PageLoading: true, DashboardErrorState: true,
    } },
  })
}

describe('CMP-261205-0005: プレビューの LOCKED にロック表示を出す', () => {
  beforeEach(() => { navigate.mockReset() })
  afterEach(() => { vi.clearAllMocks() })

  it('メンバーで未払い: 項目名・金額・購入ボタンが出て、subscribe へ遷移できる', async () => {
    const view = await render('LOCKED', lock([item()]))
    const area = view.get('[data-testid="announcement-preview-paywall"]')
    expect(area.text()).toContain('月会費')
    expect(area.text()).toMatch(/1,000/)
    expect(view.find('[data-testid="announcement-preview-locked"]').exists()).toBe(false)
    const buttons = area.findAll('[data-testid="paywall-unlock"]')
    expect(buttons).toHaveLength(1)
    await buttons[0]!.trigger('click')
    expect(navigate).toHaveBeenCalledWith('/payments/subscribe/5')
  })

  it('お知らせ・元ブログ両方の項目（和集合）を並べる', async () => {
    const view = await render('LOCKED', lock([item(), item({ paymentItemId: 6, name: '記事購読', faceAmount: 300 })]))
    const text = view.get('[data-testid="announcement-preview-paywall"]').text()
    expect(text).toContain('月会費')
    expect(text).toContain('記事購読')
    expect(view.findAll('[data-testid="announcement-preview-paywall"] [data-testid="paywall-unlock"]')).toHaveLength(2)
  })

  it('購入できない閲覧者（純 SUPPORTER・非所属の保護者）: ボタンを出さず案内文とスコープのリンクを出す', async () => {
    const view = await render('LOCKED', lock([item({ payable: false })]), { scopeLink: '/teams/alpha', scopeKind: 'TEAM' })
    const area = view.get('[data-testid="announcement-preview-paywall"]')
    expect(area.findAll('[data-testid="paywall-unlock"]')).toHaveLength(0)
    expect(area.find('[data-testid="paywall-not-payable"]').exists()).toBe(true)
    expect(area.get('[data-testid="paywall-scope-link"]').attributes('href')).toBe('/teams/alpha')
  })

  it('ロック表示の無い LOCKED（旧 BE）は従来の固定文言にフォールバックする', async () => {
    const view = await render('LOCKED', null)
    expect(view.find('[data-testid="announcement-preview-paywall"]').exists()).toBe(false)
    expect(view.get('[data-testid="announcement-preview-locked"]').text()).toContain('announcement.preview.locked')
  })

  it('LOCKED の DOM に元ページへのリンク・本文を出さない', async () => {
    const view = await render('LOCKED', lock([item()]))
    expect(view.find('[data-testid="announcement-preview-source"]').exists()).toBe(false)
    expect(view.html()).not.toContain('/blog/posts/')
    expect(view.find('article').exists()).toBe(false)
  })

  it('LOCKED 以外（ERROR）ではロック表示を出さない', async () => {
    const view = await render('ERROR', lock([item()]))
    expect(view.find('[data-testid="announcement-preview-paywall"]').exists()).toBe(false)
  })
})
