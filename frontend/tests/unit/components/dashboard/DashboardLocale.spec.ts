// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { nextTick } from 'vue'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import DashboardWidgetCard from '~/components/DashboardWidgetCard.vue'
import ja from '~/locales/ja/dashboard.json'
import en from '~/locales/en/dashboard.json'
import zh from '~/locales/zh/dashboard.json'
import ko from '~/locales/ko/dashboard.json'
import es from '~/locales/es/dashboard.json'
import de from '~/locales/de/dashboard.json'
import jaNav from '~/locales/ja/global_nav.json'
import enNav from '~/locales/en/global_nav.json'
import zhNav from '~/locales/zh/global_nav.json'
import koNav from '~/locales/ko/global_nav.json'
import esNav from '~/locales/es/global_nav.json'
import deNav from '~/locales/de/global_nav.json'

const messages = { ja: { ...ja, ...jaNav }, en: { ...en, ...enNav }, zh: { ...zh, ...zhNav }, ko: { ...ko, ...koNav }, es: { ...es, ...esNav }, de: { ...de, ...deNav } }
const locales = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const

describe('ダッシュボードの実辞書', () => {
  it('表示中の言語切替と折り畳み状態に応じて操作名と ARIA を更新する', async () => {
    const i18n = createI18n({ legacy: false, locale: 'ja', fallbackLocale: false, messages })
    const wrapper = mount(DashboardWidgetCard, {
      props: { title: 'Widget' },
      slots: { default: '<button>content</button>' },
      global: { plugins: [i18n], stubs: { Button: { emits: ['click'], template: '<button v-bind="$attrs" @click="$emit(\'click\')" />' } } },
    })
    const toggle = wrapper.get('button')
    const content = wrapper.get('[data-testid="dashboard-widget-card-content"]')
    for (const locale of locales) {
      i18n.global.locale.value = locale
      await nextTick()
      expect(toggle.attributes('aria-label')).toBe(messages[locale].dashboard.widgetCollapse)
      expect(toggle.attributes('aria-expanded')).toBe('true')
      expect(content.attributes('aria-hidden')).toBe('false')
      await toggle.trigger('click')
      expect(toggle.attributes('aria-label')).toBe(messages[locale].dashboard.widgetExpand)
      expect(toggle.attributes('aria-expanded')).toBe('false')
      expect(content.attributes('aria-hidden')).toBe('true')
      expect(content.attributes()).toHaveProperty('inert')
      await toggle.trigger('click')
    }
  })

  it.each(locales)('%s で対象キーがフォールバックなしで解決する', locale => {
    const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, messages })
    for (const key of ['global_nav.ariaLabel', 'dashboard.widgetExpand', 'dashboard.widgetCollapse', ...Object.keys(ja.timelineDashboard).map(k => `timelineDashboard.${k}`)]) {
      expect(i18n.global.te(key, locale), key).toBe(true)
      expect(i18n.global.t(key, { count: 2, time: '12:00' })).not.toBe(key)
    }
  })
})
