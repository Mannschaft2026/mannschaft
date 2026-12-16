import { beforeAll, beforeEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'

/**
 * 先行リリース A4-2 T7（CMP-261201-2347）: LP・/product の範囲外導線と文言。
 *
 * AC-1 閉鎖中（closed・unknown）は範囲外機能チップ・閉じた用途行・/pricing リンク・/features の範囲外カードを出さない
 * AC-2 開放中は従来どおり出す
 * AC-4 未取得（unknown）は隠す（fail-closed）
 * 文言: 閉鎖中だけ「有料プランは準備中」へ差し替える（LP FAQ・料金注記）
 */

const LpFeatureChips = (await import('~/components/landing/v2/LpFeatureChips.vue')).default
const LpUseCaseRow = (await import('~/components/landing/v2/LpUseCaseRow.vue')).default
const LpFinalCta = (await import('~/components/landing/v2/LpFinalCta.vue')).default
const LandingFaq = (await import('~/components/landing/LandingFaq.vue')).default
const LandingFeatures = (await import('~/components/landing/LandingFeatures.vue')).default
const IndexPage = (await import('~/pages/index.vue')).default
const ProductPage = (await import('~/pages/product.vue')).default

const CLOSED_FEATURES = ['shift', 'survey', 'billing', 'matching', 'wallet', 'village', 'karte']
const CLOSED_USE_CASES = ['clinic', 'salon', 'gym', 'restaurant', 'mansion']

function setClosure(state: ClosureState) {
  useFeatureFlagStore().closureState = state
}

/** 閉じる機能チップのキー → 表示名（ja）。forms の紹介ページ /features/forms を指すのは「アンケート・投票」（survey）。 */
const TITLE: Record<string, string> = {
  shift: 'シフト管理',
  survey: 'アンケート・投票',
  billing: '会費・決済',
  matching: 'マッチング・大会',
  wallet: 'ポイントカードウォレット',
  village: '村（コミュニティ）',
  karte: 'カルテ',
}

describe('LP の範囲外導線（先行リリース A4-2 T7）', () => {
  beforeAll(async () => {
    await useNuxtApp().$i18n.setLocale('ja')
    setClosure('open')
    await mountSuspended(LpFeatureChips)
  }, 60_000)

  beforeEach(() => setClosure('closed'))

  describe('LpFeatureChips', () => {
    it.each<ClosureState>(['closed', 'unknown'])('(AC-1/4) %s では範囲外機能のチップを出さない', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpFeatureChips)
      const labels = wrapper.findAll('button').map((b) => b.text())
      expect(labels.length).toBeGreaterThan(0)
      for (const k of CLOSED_FEATURES) {
        expect(labels, k).not.toContain(TITLE[k])
      }
      expect(labels).toContain('チーム・組織管理')
    })

    it('(AC-2) 開放中は範囲外機能のチップも出る', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpFeatureChips)
      const html = wrapper.html()
      expect(wrapper.findAll('button').length).toBe(16)
      expect(html).toContain('pi-credit-card')
      expect(html).toContain('pi-map')
    })

    it('閉鎖中の料金注記は「有料プランは準備中」、開放中は従来の注記', async () => {
      setClosure('closed')
      expect((await mountSuspended(LpFeatureChips)).text()).toContain('有料プランは準備中です。')
      setClosure('open')
      const open = (await mountSuspended(LpFeatureChips)).text()
      expect(open).toContain('たくさん選ぶと一部有料')
      expect(open).not.toContain('有料プランは準備中')
    })
  })

  describe('LpUseCaseRow', () => {
    it.each<ClosureState>(['closed', 'unknown'])('(AC-1/4) %s では閉じた用途の行を出さない', async (state) => {
      setClosure(state)
      const labels = (await mountSuspended(LpUseCaseRow)).findAll('button').map((b) => b.text())
      for (const label of ['整骨院', '美容室', 'ジム', '飲食店', 'マンション管理組合']) {
        expect(labels, label).not.toContain(label)
      }
      expect(labels).toEqual(expect.arrayContaining(['スポーツチーム', '学校', '同窓会', '町内会', 'サークル']))
      expect(labels.length).toBe(10 - CLOSED_USE_CASES.length)
    })

    it('(AC-2) 開放中は 10 件すべて出る', async () => {
      setClosure('open')
      expect((await mountSuspended(LpUseCaseRow)).findAll('button').length).toBe(10)
    })
  })

  describe('LpFinalCta', () => {
    it.each<ClosureState>(['closed', 'unknown'])('(AC-1/4) %s では /pricing リンクを出さず、FAQ を差し替える', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(LpFinalCta)
      expect(wrapper.find('a[href="/pricing"]').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('料金が気になる方は')
      expect(wrapper.text()).toContain('有料プランは準備中です。')
      expect(wrapper.text()).not.toContain('たくさん選ぶと一部有料になります')
    })

    it('(AC-2) 開放中は /pricing リンクと従来の FAQ が出る', async () => {
      setClosure('open')
      const wrapper = await mountSuspended(LpFinalCta)
      expect(wrapper.find('a[href="/pricing"]').exists()).toBe(true)
      expect(wrapper.text()).toContain('たくさん選ぶと一部有料になります')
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
    it('閉鎖中は有料プランの 2 問を「準備中」へ差し替える', async () => {
      const text = await answers('closed')
      expect(text).toContain('有料プランは準備中です。')
      expect(text).not.toContain('有料プランもご用意しています')
      expect(text).not.toContain('専用プランをご検討ください')
    })
    it('開放中は従来の回答', async () => {
      const text = await answers('open')
      expect(text).toContain('有料プランもご用意しています')
    })
  })

  describe('LandingFeatures（旧テーマ）', () => {
    it.each<ClosureState>(['closed', 'unknown'])('%s では範囲外の /features カードを出さない', async (state) => {
      setClosure(state)
      const hrefs = (await mountSuspended(LandingFeatures)).findAll('a').map((a) => a.attributes('href'))
      expect(hrefs).toEqual(['/features/team', '/features/calendar', '/features/chat', '/features/gallery'])
    })
    it('開放中は 8 件', async () => {
      setClosure('open')
      expect((await mountSuspended(LandingFeatures)).findAll('a').length).toBe(8)
    })
  })

  describe('英語で閉鎖中の料金注記', () => {
    // LpWrapText は分節を inline-block で描くので、分節末尾の通常の空白(U+0020)は描画で潰れて
    // 「free.Paid」と連結する。文間は潰れない NBSP(U+00A0) で書く（番人 landing-segments-no-edge-space と同じ規約）。
    // text() は空白の潰れを再現しないため、描画された分節そのものの末尾を検査する。
    it('2 文が NBSP で区切られて連結表示にならない', async () => {
      const i18n = useNuxtApp().$i18n
      await i18n.setLocale('en')
      try {
        setClosure('closed')
        const wrapper = await mountSuspended(LpFeatureChips)
        const segs = wrapper.findAll('span.inline-block').map((s) => s.element.textContent ?? '')
        const first = segs.findIndex((s) => s.startsWith('Core features are currently free.'))
        expect(first).toBeGreaterThanOrEqual(0)
        expect(segs[first]).toBe('Core features are currently free.\u00a0')
        expect(segs[first + 1]).toBe('Paid plans are in preparation.')
      } finally {
        await i18n.setLocale('ja')
      }
    })
  })

  describe('SEO（OGP は SSR で出る）', () => {
    async function ogDescription(): Promise<string> {
      const head = await useNuxtApp().runWithContext(() => injectHead())
      const tags = await head.resolveTags()
      return String(tags.find((tag) => tag.tag === 'meta' && tag.props.property === 'og:description')?.props.content ?? '')
    }
    it.each<ClosureState>(['closed', 'unknown'])('%s では決済に触れない説明文', async (state) => {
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
    it.each<ClosureState>(['closed', 'unknown'])('(AC-1/4) %s では /pricing と範囲外の /features を出さない', async (state) => {
      setClosure(state)
      const wrapper = await mountSuspended(ProductPage)
      const hrefs = wrapper.findAll('a').map((a) => a.attributes('href'))
      expect(hrefs).not.toContain('/pricing')
      for (const slug of ['shift', 'forms', 'billing', 'matching']) {
        expect(hrefs, slug).not.toContain(`/features/${slug}`)
      }
      expect(hrefs).toContain('/features/team')
      expect(wrapper.find('[data-testid="product-pricing-section"]').exists()).toBe(false)
      expect(wrapper.text()).not.toContain('すべてのプランを無料')
    })

    it('(AC-2) 開放中は /pricing と全 8 件の /features が出る', async () => {
      setClosure('open')
      const hrefs = (await mountSuspended(ProductPage)).findAll('a').map((a) => a.attributes('href'))
      expect(hrefs).toContain('/pricing')
      expect(hrefs.filter((h) => h?.startsWith('/features/')).length).toBe(8)
    })
  })
})
