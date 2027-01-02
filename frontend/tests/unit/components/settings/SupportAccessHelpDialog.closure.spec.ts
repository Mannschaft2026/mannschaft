import { afterAll, beforeAll, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import SupportAccessHelpDialog from '~/components/settings/SupportAccessHelpDialog.vue'

/**
 * 陣 A4-7 T13（CMP-261217-2355）: サポート閲覧の使い方の「運営にできること・できないこと」は、開放中だけ従来の文言
 * （できないことに「決済の操作」＝範囲外の決済を含む）を出し、閉鎖中・未取得・取得失敗では範囲外の語を含まない閉鎖用の
 * 文言にする（実機 E2E A47R-15）。
 */

// 起動時の公開フラグの取得は外へ出さない（開閉は各試験で直接置く）。
mockNuxtImport('useFeatureFlagsApi', () => () => ({ getAnonymousFlags: () => Promise.resolve([]), getPublicFlags: vi.fn() }))

const stubs = {
  Dialog: { props: ['visible', 'header'], template: '<div v-if="visible"><slot /><slot name="footer" /></div>' },
}

let restoreLocale: () => Promise<void>
beforeAll(async () => {
  const { $i18n } = useNuxtApp()
  const initial = $i18n.locale.value
  restoreLocale = () => $i18n.setLocale(initial)
  await $i18n.setLocale('ja')
}, 60_000)
afterAll(() => restoreLocale())

async function helpText(): Promise<string> {
  const w = await mountSuspended(SupportAccessHelpDialog, { props: { visible: true }, global: { stubs } })
  return w.text()
}

const KEY = 'supportAccess.help.limits.body'

describe('サポート閲覧の使い方の「できないこと」（範囲外の語）', () => {
  it('開放中は従来の文言を出す', async () => {
    useFeatureFlagStore().closureState = 'open'
    const text = await helpText()
    expect(text).toContain(useNuxtApp().$i18n.t(KEY))
    expect(text).toContain('決済')
  })

  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s では決済に触れない閉鎖用の文言を出す', async (state) => {
    useFeatureFlagStore().closureState = state
    const text = await helpText()
    expect(text).toContain(useNuxtApp().$i18n.t(`${KEY}_closed`))
    expect(text).not.toContain(useNuxtApp().$i18n.t(KEY))
    expect(text).not.toMatch(/決済|支払|課金|有料/)
  })
})
