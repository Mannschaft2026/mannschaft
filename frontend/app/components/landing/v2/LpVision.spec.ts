// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import messages from '../../../locales/ja/landing.json'
import LpWrapText from './LpWrapText.vue'
import LpVision from './LpVision.vue'

describe('理念セクション', () => {
  it('日本語の原文を順に表示し、見出しと締めを指定の句で区切る', async () => {
    const i18n = createI18n({ legacy: false, locale: 'ja' })
    i18n.global.setLocaleMessage('ja', messages)
    const wrapper = mount(LpVision, {
      global: { plugins: [i18n], components: { LpWrapText } },
    })
    expect(wrapper.find('h2').text()).toBe('ゆりかごから墓場まで。')
    expect(wrapper.findAll('p').map(p => p.text())).toEqual([
      'Mannschaft',
      '人は生涯を通じて、さまざまな組織に所属し、多くの人と出会い、経験を積み重ねていきます。',
      'Mannschaftは、その人の予定、活動、経験、努力、思い出をつなぎ、人生に寄り添うプラットフォームを目指します。',
      '忘れることへの不安を減らし、今やるべきことに集中できるように。',
      '過去の自分を振り返り、自分自身の成長に気づけるように。',
      'AIが発展する時代だからこそ、自ら考え、自らの言葉で表現する力を育めるように。',
      '所属する組織が変わっても、人生の記録は自分自身のものとして残り続ける。',
      '一人ひとりの人生を、ひとつにつなぐ。',
      'それがMannschaftです。',
    ])
    expect(wrapper.find('h2').findAll('span.inline-block').map(span => span.text())).toEqual(['ゆりかごから', '墓場まで。'])
    expect(wrapper.findAll('p')[7]!.findAll('span.inline-block').map(span => span.text())).toEqual(['一人ひとりの人生を、', 'ひとつにつなぐ。'])
  })
})
