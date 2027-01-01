import { afterEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import Theme1998 from '~/components/landing/themes/LandingTheme1998.vue'
import Theme2000 from '~/components/landing/themes/LandingTheme2000.vue'
import Theme2005 from '~/components/landing/themes/LandingTheme2005.vue'
import Theme2010 from '~/components/landing/themes/LandingTheme2010.vue'
import Theme2015 from '~/components/landing/themes/LandingTheme2015.vue'
import Theme2020 from '~/components/landing/themes/LandingTheme2020.vue'
import ThemeFc from '~/components/landing/themes/LandingThemeFc.vue'
import ThemeSfc from '~/components/landing/themes/LandingThemeSfc.vue'

/**
 * CMP-260905-2214: 年代別ランディングテーマは今どの画面からも使われていないが、再び使う予定で残している。
 * 戻したときに日本語の直書きや訳の漏れが出ないよう、6言語で実際に描画して確かめる。
 */
const SLOW = 60_000 // 言語の切り替えで lazy な辞書を読み込むため
const EXPECTED = {
  ja: { title: 'サービス案内', beta: 'ベータ版', menu: 'メインメニュー' },
  en: { title: 'Service guide', beta: 'Beta version', menu: 'Main menu' },
  zh: { title: '服务指南', beta: '测试版', menu: '主菜单' },
  ko: { title: '서비스 안내', beta: '베타 버전', menu: '메인 메뉴' },
  es: { title: 'Guía del servicio', beta: 'Versión beta', menu: 'Menú principal' },
  de: { title: 'Serviceübersicht', beta: 'Beta-Version', menu: 'Hauptmenü' },
} as const
const i18n = () => useNuxtApp().$i18n

describe('年代別ランディングテーマの文言', () => {
  afterEach(() => i18n().setLocale('en'))

  it.each(Object.keys(EXPECTED) as (keyof typeof EXPECTED)[])('%s で表示できる', async (lang) => {
    await i18n().setLocale(lang)
    const y2000 = await mountSuspended(Theme2000)
    const y2005 = await mountSuspended(Theme2005)
    const sfc = await mountSuspended(ThemeSfc)
    expect(y2000.get('.sidebar .titlebar-title').text()).toBe(EXPECTED[lang].title)
    expect(y2005.get('.beta-badge').attributes('aria-label')).toBe(EXPECTED[lang].beta)
    expect(sfc.get('.sfc-section').attributes('aria-label')).toBe(EXPECTED[lang].menu)
    const others = []
    for (const theme of [Theme1998, Theme2010, Theme2015, Theme2020, ThemeFc]) others.push(await mountSuspended(theme))
    for (const wrapper of [y2000, y2005, sfc, ...others]) {
      const html = wrapper.html()
      expect(html).not.toMatch(/landing\.[a-z_]+\./)
      if (lang !== 'ja') expect(html.replace(/<!--[\s\S]*?-->/g, '')).not.toMatch(/[ぁ-んァ-ヶ]/)
    }
  }, SLOW)
})
