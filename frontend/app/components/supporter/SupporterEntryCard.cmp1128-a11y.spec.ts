// @vitest-environment happy-dom
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { computed } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import SupporterEntryCard from './SupporterEntryCard.vue'
import type { SupportedLocale } from '~/utils/normalizeLocale'
import de from '~/locales/de/common.json'
import en from '~/locales/en/common.json'
import es from '~/locales/es/common.json'
import ja from '~/locales/ja/common.json'
import ko from '~/locales/ko/common.json'
import zh from '~/locales/zh/common.json'

/**
 * CMP-261010-1128 アリシゼーション #4（低・FE a11y 試練）: 入口カード `SupporterEntryCard` の状態の文言の読み上げ。
 *
 * 現状（`SupporterEntryCard.vue:57-62`）は「承認待ちです」が v-if の素の <p> で、`role="status"` も `aria-live` も無い。
 * 申請で followStatus が NONE → PENDING になっても、支援技術に状態の変化が伝わらない。
 *
 * 試練が定める契約（部品単体）:
 * - カードは followStatus にかかわらず、状態の文言を入れる live region（`role="status"` か `aria-live="polite"`）を常に持つ
 *   （NONE のときは空でよい）。live region を文言と一緒に差し込むと読み上げないスクリーンリーダーがあるため。
 * - PENDING になったら「承認待ちです」（`supporter-entry-status`）がその**同じ** live region の中に出る。
 * - 6 言語で同じ（訳は各言語の common.json）。
 * フォーカスの移動は出し分けの部品 ScopeDeniedEntry の spec（ScopeDeniedEntry.cmp1128-alicization.spec.ts）が固定する。
 */

const messages = { ja, en, zh, ko, es, de }
const LOCALES: readonly SupportedLocale[] = ['ja', 'en', 'zh', 'ko', 'es', 'de']
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('computed', computed)

const ButtonStub = {
  props: ['label', 'disabled', 'loading'],
  emits: ['click'],
  template: '<button type="button" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>',
}
const LIVE = '[role="status"], [aria-live="polite"]'

function mountCard(locale: SupportedLocale) {
  return mount(SupporterEntryCard, {
    props: { name: 'Hidden Club', followStatus: 'NONE', submitting: false, messageKey: null },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages })],
      stubs: { Button: ButtonStub },
    },
  })
}

describe.each(LOCALES)('SupporterEntryCard の状態の live region（%s）', (locale) => {
  const t = createI18n({ legacy: false, locale, messages: structuredClone(messages) }).global.t

  it('申請前（NONE）から live region がカードの中にある', () => {
    const wrapper = mountCard(locale)
    expect(wrapper.find('[data-testid="supporter-entry-card"]').findAll(LIVE).length).toBeGreaterThanOrEqual(1)
  })

  it('NONE → PENDING で「承認待ちです」が、申請前からあった同じ live region の中に出る', async () => {
    const wrapper = mountCard(locale)
    const before = wrapper.find('[data-testid="supporter-entry-card"]').element.querySelectorAll(LIVE)
    const regions = Array.from(before)

    await wrapper.setProps({ followStatus: 'PENDING' })

    const status = wrapper.find('[data-testid="supporter-entry-status"]')
    expect(status.text()).toBe(t('common.supporterEntry.statusPending'))
    const region = status.element.closest(LIVE)
    expect(region, '「承認待ちです」が role="status" か aria-live="polite" の中にある').not.toBeNull()
    expect(regions.includes(region as Element), '申請前からあった live region と同じ要素').toBe(true)
  })

  it('対照: エラーの文言は従来どおり role="alert"（live region の追加で alert を status に変えない）', async () => {
    const wrapper = mountCard(locale)
    await wrapper.setProps({ messageKey: 'common.supporterEntry.alreadyApplied' })
    const message = wrapper.find('[data-testid="supporter-entry-message"]')
    expect(message.text()).toBe(t('common.supporterEntry.alreadyApplied'))
    expect(message.attributes('role')).toBe('alert')
  })
})
