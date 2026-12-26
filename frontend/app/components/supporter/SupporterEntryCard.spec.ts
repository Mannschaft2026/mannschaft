// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { computed } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import SupporterEntryCard from './SupporterEntryCard.vue'
import SupporterPendingCancelCard from './SupporterPendingCancelCard.vue'
import en from '~/locales/en/common.json'
import ja from '~/locales/ja/common.json'

/**
 * CMP-261010-1128 AC-1128-30・32・33b（FE 試練）: 入口カードと取消カードの部品契約。
 * 判定・要求は持たない表示部品（判定は useSupporterEntry、出し分けは ScopeDeniedEntry）。
 *
 * 試練が定める契約:
 * - `components/supporter/SupporterEntryCard.vue`
 *     props: `name: string`・`followStatus: 'NONE' | 'PENDING' | 'APPROVED'`・`submitting: boolean`・`messageKey: string | null`
 *     emit: `apply`・`cancel`・`refresh`
 *     data-testid: `supporter-entry-card`・`supporter-entry-apply`（NONE のとき）・`supporter-entry-status`（PENDING のとき）・
 *       `supporter-entry-cancel`（PENDING のとき）・`supporter-entry-refresh`（PENDING のとき）・`supporter-entry-message`（messageKey があるとき。role="alert"）
 *     送信中（submitting）はボタンを押せない（連打の二重送信を部品でも防ぐ）。
 * - `components/supporter/SupporterPendingCancelCard.vue`（入口 404 で本人が PENDING のとき。名前を受け取らない）
 *     props: `submitting: boolean`・`messageKey: string | null`
 *     emit: `cancel`
 *     data-testid: `supporter-pending-cancel-card`・`supporter-pending-cancel`・`supporter-entry-message`
 */

const load = (l: string): Record<string, unknown> => JSON.parse(readFileSync(resolve('app/locales', l, 'common.json'), 'utf-8'))
function tr(key: string, lang = 'en'): string {
  const v = key.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), load(lang))
  if (typeof v !== 'string') throw new Error(`${lang}/common.json に ${key} が無い`)
  return v
}
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('computed', computed)

const ButtonStub = {
  props: ['label', 'disabled', 'loading'],
  emits: ['click'],
  template: '<button type="button" :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>',
}
const global = (locale: 'en' | 'ja' = 'en') => ({
  plugins: [createI18n({ legacy: false, locale, messages: { en, ja } as never })],
  stubs: { Button: ButtonStub },
})
const q = (id: string) => `[data-testid="${id}"]`

describe('SupporterEntryCard', () => {
  it('NONE: 名前・見出し・説明・「サポーター申請」を出し、押すと apply を emit する', async () => {
    const wrapper = mount(SupporterEntryCard, {
      props: { name: 'Hidden Club', followStatus: 'NONE', submitting: false, messageKey: null },
      global: global(),
    })
    const card = wrapper.find(q('supporter-entry-card'))
    expect(card.text()).toContain('Hidden Club')
    expect(card.text()).toContain(tr('common.supporterEntry.title'))
    expect(card.text()).toContain(tr('common.supporterEntry.description'))
    await wrapper.find(q('supporter-entry-apply')).trigger('click')
    expect(wrapper.emitted('apply')).toHaveLength(1)
    expect(wrapper.find(q('supporter-entry-cancel')).exists()).toBe(false)
    expect(wrapper.find(q('supporter-entry-message')).exists()).toBe(false)
  })

  it('PENDING: 承認待ち・取消・状態を更新を出し、それぞれ cancel・refresh を emit する', async () => {
    const wrapper = mount(SupporterEntryCard, {
      props: { name: 'Hidden Club', followStatus: 'PENDING', submitting: false, messageKey: null },
      global: global(),
    })
    expect(wrapper.find(q('supporter-entry-status')).text()).toContain(tr('common.supporterEntry.statusPending'))
    expect(wrapper.find(q('supporter-entry-apply')).exists()).toBe(false)
    await wrapper.find(q('supporter-entry-cancel')).trigger('click')
    await wrapper.find(q('supporter-entry-refresh')).trigger('click')
    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(wrapper.emitted('refresh')).toHaveLength(1)
  })

  it('送信中は申請ボタンを押せない', async () => {
    const wrapper = mount(SupporterEntryCard, {
      props: { name: 'Hidden Club', followStatus: 'NONE', submitting: true, messageKey: null },
      global: global(),
    })
    expect(wrapper.find(q('supporter-entry-apply')).attributes('disabled')).toBeDefined()
    await wrapper.find(q('supporter-entry-apply')).trigger('click')
    expect(wrapper.emitted('apply')).toBeUndefined()
  })

  it('messageKey の文言を role="alert" で出す（ja でもその言語の訳）', () => {
    const wrapper = mount(SupporterEntryCard, {
      props: { name: 'Hidden Club', followStatus: 'NONE', submitting: false, messageKey: 'common.supporterEntry.alreadyApplied' },
      global: global('ja'),
    })
    const msg = wrapper.find(q('supporter-entry-message'))
    expect(msg.attributes('role')).toBe('alert')
    expect(msg.text()).toBe(tr('common.supporterEntry.alreadyApplied', 'ja'))
  })

  it('名前は文字列として出し、HTML として解釈しない', () => {
    const wrapper = mount(SupporterEntryCard, {
      props: { name: '<img src=x onerror=alert(1)>', followStatus: 'NONE', submitting: false, messageKey: null },
      global: global(),
    })
    expect(wrapper.find(q('supporter-entry-card')).exists()).toBe(true)
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('<img src=x onerror=alert(1)>')
  })
})

describe('SupporterPendingCancelCard', () => {
  it('承認待ちの案内と取消を出し、押すと cancel を emit する。名前の props を持たない', async () => {
    const wrapper = mount(SupporterPendingCancelCard, {
      props: { submitting: false, messageKey: null },
      global: global(),
    })
    const card = wrapper.find(q('supporter-pending-cancel-card'))
    expect(card.text()).toContain(tr('common.supporterEntry.pendingCancelMessage'))
    expect(wrapper.find(q('supporter-pending-cancel')).text()).toBe(tr('common.supporterEntry.cancel'))
    await wrapper.find(q('supporter-pending-cancel')).trigger('click')
    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect(Object.keys((SupporterPendingCancelCard as { props?: Record<string, unknown> }).props ?? {})).not.toContain('name')
  })

  it('送信中は取消を押せない', async () => {
    const wrapper = mount(SupporterPendingCancelCard, {
      props: { submitting: true, messageKey: null },
      global: global(),
    })
    await wrapper.find(q('supporter-pending-cancel')).trigger('click')
    expect(wrapper.emitted('cancel')).toBeUndefined()
  })
})
