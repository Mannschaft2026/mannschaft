import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import ModuleSettingsGuideContent from './ModuleSettingsGuideContent.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// 陣 A4-7 T12（CMP-261217-2355）: 機能設定ガイドの「使えないスイッチがあるとき」の項目は、開放中だけ有料プラン・
// 無料プランの上限に触れる従来の文言を出し、閉鎖中・未取得・取得失敗では範囲外の語を含まない閉鎖用の文言にする。
const h = vi.hoisted(() => ({ anonymous: vi.fn().mockResolvedValue([]) }))
mockNuxtImport('useFeatureFlagsApi', () => () => ({
  getPublicFlags: vi.fn().mockResolvedValue([]),
  getAnonymousFlags: h.anonymous,
}))

const FORBIDDEN = /有料|プラン|料金|契約/

type Items = Record<'paid' | 'limit' | 'level', string>
const ja = JSON.parse(readFileSync(resolve('app/locales/ja/common.json'), 'utf-8')) as {
  module_settings_guide: { restrictions: { items: Items; closedItems?: Partial<Items> } }
}
const restrictions = ja.module_settings_guide.restrictions

let restoreLocale: () => Promise<void>
beforeAll(async () => {
  const { $i18n } = useNuxtApp()
  const initial = $i18n.locale.value
  restoreLocale = () => $i18n.setLocale(initial)
  await $i18n.setLocale('ja')
}, 60_000)
afterAll(() => restoreLocale())

beforeEach(() => {
  h.anonymous.mockReset().mockResolvedValue([])
})

async function setState(state: 'closed' | 'unknown' | 'failed' | 'open') {
  const store = useFeatureFlagStore()
  if (state === 'failed') {
    store.closureState = 'open'
    h.anonymous.mockRejectedValueOnce(new Error('network'))
    await expect(store.refreshClosureState()).rejects.toThrow('network')
    expect(store.closureState).toBe('unknown')
    return
  }
  store.closureState = state
}

async function restrictionItems(): Promise<string[]> {
  const wrapper = await mountSuspended(ModuleSettingsGuideContent, {
    global: { stubs: { SectionCard: { template: '<section><slot /></section>' } } },
  })
  return wrapper.findAll('ul > li').map(li => li.text())
}

describe('ModuleSettingsGuideContent の制限の説明（範囲外の語）', () => {
  it('開放中は従来の 3 項目（有料プラン・上限・レベル）をそのまま出す', async () => {
    await setState('open')
    expect(await restrictionItems()).toEqual([restrictions.items.paid, restrictions.items.limit, restrictions.items.level])
  })

  it.each(['closed', 'unknown', 'failed'] as const)('%s では有料・プランに触れず、閉鎖用の文言に差し替える', async (state) => {
    await setState(state)
    const items = await restrictionItems()
    expect(items).toEqual([restrictions.closedItems?.paid, restrictions.closedItems?.limit, restrictions.items.level])
    for (const item of items) expect(item).not.toMatch(FORBIDDEN)
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s: 閉鎖用の文言が 2 項目ともある', (locale) => {
    const messages = JSON.parse(readFileSync(resolve('app/locales', locale, 'common.json'), 'utf-8')) as typeof ja
    const closed = messages.module_settings_guide.restrictions.closedItems
    expect(closed?.paid?.length ?? 0).toBeGreaterThan(0)
    expect(closed?.limit?.length ?? 0).toBeGreaterThan(0)
  })
})
