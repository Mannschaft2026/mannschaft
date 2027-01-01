import { beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { resolveTags } from 'unhead/utils'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'

/**
 * LP・/product・/use-cases の範囲外機能の出し方（CMP-261201-2347）。
 *
 * 先行リリース A4-2 T7 では閉鎖中は範囲外の項目を「隠す」としていたが、A4-5 T10（マスター判断 2026-12-17）で
 * LP（公開の紹介面）に限り「隠さず工事中の札を付けて押せなくする」に改めた。アプリ画面は従来どおり隠す。
 *
 * AC-8b 閉鎖・unknown・失敗のとき、チップは 16 件。範囲外 8 件は button・a でなく札付きで、クリック・Enter でダイアログが開かない。
 *       survey を含む範囲内は button。開放中は 16 件すべて button で札 0
 * AC-8c 範囲内チップのダイアログで、範囲外の points に札が付き、閉じた slug の旧データの展開が出ない
 * AC-8d LpScopeTabs の 4 項目に札が付く
 * AC-8e 用途の行は 10 件。閉じた 5 件は札付きで押せず、a[href] もモーダルも無い
 * AC-8f 範囲内の v2 用途 5 件は LP 内のモーダルと詳細 URL の両方で棚卸し表の項目に札。旧 4 ページは benefits・features_used に札、
 *       desc・detail は工事中の文言。開放中は札 0 で従来の文言
 * AC-8g LpFinalCta は閉鎖中に料金の文言＋札があり a[href="/pricing"] が 0。FAQ 0・8・9 は工事中の文言。開放中はリンクと従来の FAQ
 * AC-8h 旧 FAQ・料金注記が工事中の趣旨。en の分節の間は NBSP
 * AC-8i /product は 8 件（リンク 4＋札 4）。料金節は札付きで /pricing へのリンクは無い。開放中は 8 リンク＋/pricing
 * AC-8j LandingFeatures はリンク 4＋札 4
 * AC-8l 閉鎖中は閉鎖先への a[href] が 0、札が 1 件以上。開放中は札 0
 * AC-8p unknown→open で札が消え、再読込なしで押せるようになる
 */

const LpFeatureChips = (await import('~/components/landing/v2/LpFeatureChips.vue')).default
const LpFeatureDialog = (await import('~/components/landing/v2/LpFeatureDialog.vue')).default
const LpScopeTabs = (await import('~/components/landing/v2/LpScopeTabs.vue')).default
const LpUseCaseRow = (await import('~/components/landing/v2/LpUseCaseRow.vue')).default
const LpUseCaseDialog = (await import('~/components/landing/v2/LpUseCaseDialog.vue')).default
const LpFinalCta = (await import('~/components/landing/v2/LpFinalCta.vue')).default
const LandingFaq = (await import('~/components/landing/LandingFaq.vue')).default
const LandingFeatures = (await import('~/components/landing/LandingFeatures.vue')).default
const IndexPage = (await import('~/pages/index.vue')).default
const ProductPage = (await import('~/pages/product.vue')).default
const UseCasePage = (await import('~/pages/use-cases/[slug].vue')).default

const BADGE = '[data-testid="under-construction-badge"]'
const NOTE = '[data-testid="under-construction-note"]'
const DISABLED = '[aria-disabled="true"]'
/** PrimeVue Dialog は body へ Teleport されるので、開閉だけを見るスタブに替える。 */
const DialogStub = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" data-testid="dialog-stub"><slot /><slot name="footer" /></div>',
}
const stubs = { global: { stubs: { Dialog: DialogStub } } }

/** 範囲外のチップ（札を付ける 8 件）→ 表示名（ja）。 */
const CLOSED_CHIP_TITLES = [
  '予約管理',
  'シフト管理',
  'ファイル共有',
  '会費・決済',
  'マッチング・大会',
  'ポイントカードウォレット',
  'カルテ',
  '村（コミュニティ）',
]
/** 範囲内のチップ（札なし・button）。survey（アンケート・投票）と回覧板・電子印鑑は閉鎖中も使えるので札を付けない。 */
const OPEN_CHIP_TITLES = [
  'チーム・組織管理',
  'スケジュール・出欠',
  'チャット',
  'タイムライン',
  '回覧板・電子印鑑',
  'アンケート・投票',
  '緊急安否確認',
  'QR会員証',
]
const CLOSED_USE_CASES = ['整骨院', '美容室', 'ジム', '飲食店', 'マンション管理組合']
const OPEN_USE_CASES = ['スポーツチーム', '学校', '同窓会', '町内会', 'サークル']

function setClosure(state: ClosureState) {
  useFeatureFlagStore().closureState = state
}

const CLOSED_STATES: ClosureState[] = ['closed', 'unknown']

describe('LP の範囲外機能を工事中の札で出す（A4-2 T7 → A4-5 T10）', () => {
  beforeAll(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
    setClosure('open')
    await mountSuspended(LpFeatureChips, stubs)
  }, 60_000)

  beforeEach(() => setClosure('closed'))

  describe('LpFeatureChips', () => {
    it.each(CLOSED_STATES)('(AC-8b) %s ではチップ 16 件。範囲外 8 件は札付きの div で、範囲内 8 件は button', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpFeatureChips, stubs)
      const buttons = wrapper.findAll('#lp-features button[data-testid="lp-feature-chip"]').map((b) => b.text())
      const disabled = wrapper.findAll(`[data-testid="lp-feature-chip"]${DISABLED}`)
      expect(buttons.length + disabled.length).toBe(16)
      expect(buttons.sort()).toEqual([...OPEN_CHIP_TITLES].sort())
      expect(disabled.length).toBe(8)
      for (const d of disabled) {
        expect(d.element.tagName).toBe('DIV')
        expect(d.attributes('tabindex')).toBeUndefined()
        expect(d.find(BADGE).exists()).toBe(true)
        expect(d.find('a').exists()).toBe(false)
      }
      const disabledTitles = disabled.map((d) => d.text())
      for (const title of CLOSED_CHIP_TITLES) {
        expect(disabledTitles.some((t) => t.includes(title)), title).toBe(true)
      }
      expect(wrapper.findAll(NOTE).length).toBe(1)
    })

    it('(AC-8b) 札付きのチップはクリックしても Enter でもダイアログが開かない（対照: 範囲内の button は開く）', async () => {
      const wrapper = await mountSuspended(LpFeatureChips, stubs)
      for (const d of wrapper.findAll(`[data-testid="lp-feature-chip"]${DISABLED}`)) {
        await d.trigger('click')
        await d.trigger('keydown', { key: 'Enter' })
      }
      expect(wrapper.find('[data-testid="dialog-stub"]').exists()).toBe(false)
      await wrapper.get('button[data-testid="lp-feature-chip"]').trigger('click')
      expect(wrapper.find('[data-testid="dialog-stub"]').exists()).toBe(true)
    })

    it('(AC-8b) 開放中は 16 件すべて button で札 0・注記なし', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpFeatureChips, stubs)
      expect(wrapper.findAll('button[data-testid="lp-feature-chip"]').length).toBe(16)
      expect(wrapper.findAll(BADGE).length).toBe(0)
      expect(wrapper.find(NOTE).exists()).toBe(false)
      expect(wrapper.find(DISABLED).exists()).toBe(false)
    })

    it('(AC-8p) unknown→open で札が消え、再読込なしで押せるようになる', async () => {
      setClosure('unknown')
      const wrapper = await mountSuspended(LpFeatureChips, stubs)
      expect(wrapper.findAll(BADGE).length).toBe(8)
      setClosure('open')
      await nextTick()
      expect(wrapper.findAll(BADGE).length).toBe(0)
      expect(wrapper.findAll('button[data-testid="lp-feature-chip"]').length).toBe(16)
    })

    it('(AC-8h) 閉鎖中の料金注記は「工事中」、開放中は従来の注記', async () => {
      expect((await mountSuspended(LpFeatureChips, stubs)).text()).toContain('有料プランは工事中です。')
      setClosure('open')
      const open = (await mountSuspended(LpFeatureChips, stubs)).text()
      expect(open).toContain('たくさん選ぶと一部有料')
      expect(open).not.toContain('工事中')
    })
  })

  describe('LpFeatureDialog（範囲内チップのダイアログ）', () => {
    const schedule = { key: 'schedule', icon: 'pi pi-calendar', slug: 'calendar' }
    const survey = { key: 'survey', icon: 'pi pi-chart-bar', slug: 'forms' }

    it.each(CLOSED_STATES)('(AC-8c) %s では範囲外の points（Google カレンダー同期）に札が付く', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpFeatureDialog, { props: { visible: true, feature: schedule }, ...stubs })
      const items = wrapper.findAll('li[data-testid="lp-feature-point"]')
      expect(items.length).toBe(3)
      const badged = items.filter((li) => li.find(BADGE).exists())
      expect(badged.length).toBe(1)
      expect(badged[0]!.text()).toContain('Googleカレンダー')
    })

    it('(AC-8c) 閉鎖中は閉じた slug（forms）の旧データの展開を出さない（開放中は出す）', async () => {
      const closed = await mountSuspended(LpFeatureDialog, { props: { visible: true, feature: survey }, ...stubs })
      expect(closed.find('[aria-expanded]').exists()).toBe(false)
      setClosure('open')
      const open = await mountSuspended(LpFeatureDialog, { props: { visible: true, feature: survey }, ...stubs })
      expect(open.find('[aria-expanded]').exists()).toBe(true)
    })

    it('(AC-8c) 開放中は points に札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpFeatureDialog, { props: { visible: true, feature: schedule }, ...stubs })
      expect(wrapper.findAll(BADGE).length).toBe(0)
    })
  })

  describe('LpScopeTabs', () => {
    async function badgedItems(state: ClosureState): Promise<string[]> {
      setClosure(state)
      const wrapper = await mountSuspended(LpScopeTabs)
      const out: string[] = []
      for (const tab of wrapper.findAll('[role="tab"]')) {
        await tab.trigger('click')
        await nextTick()
        out.push(...wrapper.findAll('li').filter((li) => li.find(BADGE).exists()).map((li) => li.text()))
      }
      return out
    }
    it.each(CLOSED_STATES)('(AC-8d) %s では 4 項目（ウォレット・シフト・会費・住民台帳）に札が付く', async (state) => {
      const items = await badgedItems(state)
      expect(items.length).toBe(4)
      for (const kw of ['ポイントカード', 'シフト', '会費', '住民台帳']) {
        expect(items.some((t) => t.includes(kw)), kw).toBe(true)
      }
    })
    it('(AC-8d) 開放中は札 0', async () => {
      expect(await badgedItems('open')).toEqual([])
    })
  })

  describe('LpUseCaseRow', () => {
    it.each(CLOSED_STATES)('(AC-8e) %s では 10 件。閉じた 5 件は札付きの div で押せない', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpUseCaseRow, stubs)
      const buttons = wrapper.findAll('#lp-usecases button').map((b) => b.text())
      const disabled = wrapper.findAll(`#lp-usecases ${DISABLED}`)
      expect(buttons.length + disabled.length).toBe(10)
      expect(buttons.sort()).toEqual([...OPEN_USE_CASES].sort())
      for (const label of CLOSED_USE_CASES) {
        expect(disabled.some((d) => d.text().includes(label)), label).toBe(true)
      }
      for (const d of disabled) {
        expect(d.element.tagName).toBe('DIV')
        expect(d.find(BADGE).exists()).toBe(true)
        await d.trigger('click')
      }
      expect(wrapper.find('a[href]').exists()).toBe(false)
      expect(wrapper.find('[data-testid="dialog-stub"]').exists()).toBe(false)
      expect(wrapper.findAll(NOTE).length).toBe(1)
    })

    it('(AC-8e) 開放中は 10 件すべて押せて札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpUseCaseRow, stubs)
      expect(wrapper.findAll('#lp-usecases button').length).toBe(10)
      expect(wrapper.findAll(BADGE).length).toBe(0)
    })
  })

  describe('用途の中身（LP 内のモーダルと詳細 URL）', () => {
    const school = { key: 'school', icon: 'pi pi-graduation-cap', pageKey: 'school' }

    it.each(CLOSED_STATES)('(AC-8f) %s では school のモーダルで会費・フォーム・時間割に札が付く', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpUseCaseDialog, { props: { visible: true, useCase: school }, ...stubs })
      const storyBadged = wrapper.findAll('li').filter((li) => li.find(BADGE).exists()).map((li) => li.text())
      expect(storyBadged.length).toBe(3)
      for (const kw of ['PTA会費', 'フォーム', '時間割']) expect(storyBadged.some((t) => t.includes(kw)), kw).toBe(true)
      const chipBadged = wrapper.findAll('[data-testid="lp-usecase-chip"]').filter((c) => c.find(BADGE).exists())
      expect(chipBadged.map((c) => c.text()).join(' ')).toContain('会費・決済')
      expect(chipBadged.map((c) => c.text()).join(' ')).toContain('時間割管理')
      expect(chipBadged.length).toBe(2)
    })

    it('(AC-8f) 開放中は school のモーダルに札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpUseCaseDialog, { props: { visible: true, useCase: school }, ...stubs })
      expect(wrapper.findAll(BADGE).length).toBe(0)
    })

    it('(AC-8f/8l) 閉鎖中の /use-cases/school は story・chips に札があり、閉鎖先への a[href] が無い', async () => {
      const wrapper = await mountSuspended(UseCasePage, { route: '/use-cases/school' })
      expect(wrapper.find('h1').text()).toContain('学校')
      expect(wrapper.findAll(BADGE).length).toBe(5)
      const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
      expect(hrefs.filter((h) => h?.startsWith('/features/') || h === '/pricing')).toEqual([])
    })

    it('(AC-8f) 開放中の /use-cases/school は札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(UseCasePage, { route: '/use-cases/school' })
      expect(wrapper.findAll(BADGE).length).toBe(0)
    })

    it('(AC-8f) 閉鎖中の旧ページ /use-cases/sports は benefits・features_used に札、desc・detail は工事中の文言', async () => {
      const wrapper = await mountSuspended(UseCasePage, { route: '/use-cases/sports' })
      const badged = wrapper.findAll('li, [data-testid="lp-usecase-chip"]').filter((e) => e.find(BADGE).exists()).map((e) => e.text())
      for (const kw of ['会費徴収', '会費管理', 'シフト管理']) expect(badged.some((t) => t.includes(kw)), kw).toBe(true)
      expect(badged.length).toBe(3)
      const text = wrapper.text()
      expect(text).toContain('シフト調整・成績・順位記録は工事中')
      expect(text).toContain('会費徴収は工事中')
      expect(text).not.toContain('シフト調整、出欠確認、成績・順位記録まで')
    })

    it('(AC-8f) 開放中の旧ページ /use-cases/sports は札 0 で従来の文言', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(UseCasePage, { route: '/use-cases/sports' })
      expect(wrapper.findAll(BADGE).length).toBe(0)
      expect(wrapper.text()).toContain('シフト調整、出欠確認、成績・順位記録まで')
      expect(wrapper.text()).not.toContain('工事中')
    })
  })

  describe('LpFinalCta', () => {
    it.each(CLOSED_STATES)('(AC-8g) %s では料金の文言＋札があり /pricing リンクが無い。FAQ 0・8・9 は工事中の文言', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpFinalCta)
      expect(wrapper.find('a[href="/pricing"]').exists()).toBe(false)
      const pricing = wrapper.get('[data-testid="lp-cta-pricing-under-construction"]')
      expect(pricing.text()).toContain('料金が気になる方は')
      expect(pricing.text()).toContain('料金プランを見る')
      expect(pricing.find(BADGE).exists()).toBe(true)
      const text = wrapper.text()
      expect(text).toContain('有料プランは工事中です。')
      expect(text).not.toContain('たくさん選ぶと一部有料になります')
      expect(text).toContain('会費の代理支払いは現在工事中')
      expect(text).not.toContain('会費のお支払いなどを代理で操作できます')
      expect(text).toContain('不在アラート')
      expect(text).not.toContain('ご家族へ自動でお知らせします')
    })

    it('(AC-8g) 開放中は /pricing リンクと従来の FAQ が出て札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpFinalCta)
      expect(wrapper.find('a[href="/pricing"]').exists()).toBe(true)
      expect(wrapper.findAll(BADGE).length).toBe(0)
      const text = wrapper.text()
      expect(text).toContain('たくさん選ぶと一部有料になります')
      expect(text).toContain('会費のお支払いなどを代理で操作できます')
      expect(text).toContain('ご家族へ自動でお知らせします')
      expect(text).not.toContain('工事中')
    })
  })

  describe('LandingFaq（旧テーマの FAQ）', () => {
    async function answers(state: ClosureState): Promise<string> {
      setClosure(state)
      const wrapper = await mountSuspended(LandingFaq)
      await wrapper.get('#faq-button-0').trigger('click')
      await wrapper.get('#faq-button-1').trigger('click')
      return wrapper.text()
    }
    it('(AC-8h) 閉鎖中は有料プランの 2 問を「工事中」へ差し替える', async () => {
      const text = await answers('closed')
      expect(text).toContain('有料プランは工事中です。')
      expect(text).not.toContain('有料プランもご用意しています')
      expect(text).not.toContain('専用プランをご検討ください')
    })
    it('開放中は従来の回答', async () => {
      const text = await answers('open')
      expect(text).toContain('有料プランもご用意しています')
    })
  })

  describe('LandingFeatures（旧テーマ）', () => {
    it.each(CLOSED_STATES)('(AC-8j) %s ではリンク 4＋札 4', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LandingFeatures)
      const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
      expect(hrefs).toEqual(['/features/team', '/features/calendar', '/features/chat', '/features/gallery'])
      const disabled = wrapper.findAll(DISABLED)
      expect(disabled.length).toBe(4)
      for (const d of disabled) {
        expect(d.element.tagName).toBe('DIV')
        expect(d.find(BADGE).exists()).toBe(true)
      }
    })
    it('開放中は 8 リンクで札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LandingFeatures)
      expect(wrapper.findAll('a').length).toBe(8)
      expect(wrapper.findAll(BADGE).length).toBe(0)
    })
  })

  describe('英語で閉鎖中の料金注記', () => {
    // LpWrapText は分節を inline-block で描くので、分節末尾の通常の空白(U+0020)は描画で潰れて
    // 「free.Paid」と連結する。文間は潰れない NBSP(U+00A0) で書く（番人 landing-segments-no-edge-space と同じ規約）。
    it('(AC-8h) 2 文が NBSP で区切られ、工事中の趣旨', async () => {
      const i18n = useNuxtApp().$i18n
      await i18n.setLocale('en')
      try {
        const wrapper = await mountSuspended(LpFeatureChips, stubs)
        const segs = wrapper.findAll('span.inline-block').map((s) => s.element.textContent ?? '')
        const first = segs.findIndex((s) => s.startsWith('Core features are currently free.'))
        expect(first).toBeGreaterThanOrEqual(0)
        expect(segs[first]).toBe('Core features are currently free.\u00a0')
        expect(segs[first + 1]).toBe('Paid plans are under construction.')
      } finally {
        await i18n.setLocale('ja')
      }
    })
  })

  describe('SEO（OGP は SSR で出る）', () => {
    async function ogDescription(): Promise<string> {
      const head = await useNuxtApp().runWithContext(() => injectHead())
      const tags = resolveTags(head)
      return String(tags.find((tag) => tag.tag === 'meta' && tag.props.property === 'og:description')?.props.content ?? '')
    }
    it.each(CLOSED_STATES)('(AC-8m) %s では決済に触れない説明文', async (state) => {
      setClosure(state)
      await mountSuspended(IndexPage)
      await nextTick()
      expect(await ogDescription()).toContain('チャットまで')
      expect(await ogDescription()).not.toContain('決済')
    })
    it('開放中は従来の説明文', async () => {
      setClosure('open')
      await mountSuspended(IndexPage)
      await nextTick()
      expect(await ogDescription()).toContain('決済まで')
    })
  })

  describe('/product', () => {
    it.each(CLOSED_STATES)('(AC-8i/8l) %s では機能 8 件（リンク 4＋札 4）、料金節は札付きで /pricing へのリンクが無い', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(ProductPage)
      const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
      expect(hrefs).not.toContain('/pricing')
      for (const slug of ['shift', 'forms', 'billing', 'matching']) {
        expect(hrefs, slug).not.toContain(`/features/${slug}`)
      }
      expect(hrefs.filter((h) => h?.startsWith('/features/'))).toEqual([
        '/features/team', '/features/calendar', '/features/chat', '/features/gallery',
      ])
      const cards = wrapper.findAll(`[data-testid="product-feature-card"]${DISABLED}`)
      expect(cards.length).toBe(4)
      for (const c of cards) {
        expect(c.element.tagName).toBe('DIV')
        expect(c.find(BADGE).exists()).toBe(true)
      }
      const pricing = wrapper.get('[data-testid="product-pricing-section"]')
      expect(pricing.find(BADGE).exists()).toBe(true)
      expect(pricing.text()).toContain('料金プラン')
      expect(pricing.text()).toContain('プランを見る')
      expect(pricing.text()).toContain('有料プランは工事中です。')
      expect(pricing.text()).not.toContain('すべてのプランを無料')
      expect(wrapper.findAll(NOTE).length).toBe(1)
    })

    it('(AC-8i) 開放中は /pricing と全 8 件の /features が出て札 0', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(ProductPage)
      const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
      expect(hrefs).toContain('/pricing')
      expect(hrefs.filter((h) => h?.startsWith('/features/')).length).toBe(8)
      expect(wrapper.findAll(BADGE).length).toBe(0)
      expect(wrapper.get('[data-testid="product-pricing-section"]').text()).toContain('すべてのプランを無料')
    })
  })
})
