import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import SettingsLoginHistorySection from '~/components/settings/SettingsLoginHistorySection.vue'

/**
 * アカウント設定のログイン履歴が、サーバーの返す全種別を画面の言語で出す（CMP-260905-2214）。
 * 専用のログイン履歴ページと対応表が分かれていたため、新しい端末からのログインなどが列挙名のまま出ていた。
 */
// 6言語の切り替えごとにロケールファイルを読み込むので、既定の 5 秒では足りないことがある
const SLOW = 60_000
// サーバーが返しうる種別（AUTH に属する列挙）を実物から読み、増えたのに訳が無ければ落とす
const TYPES = [...readFileSync(resolve(process.cwd(), '../backend/src/main/java/com/mannschaft/app/auth/AuditEventType.java'), 'utf-8')
  .matchAll(/^\s*([A-Z_]+)\(AuditEventCategory\.AUTH\)/gm)].map((m) => m[1]!)
const mount = () => mountSuspended(SettingsLoginHistorySection, {
  props: {
    loginHistory: TYPES.map((eventType, id) => ({ id, eventType, method: null, ipAddress: null, userAgent: null, createdAt: '2026-12-30T00:00:00Z' })) as never,
    loginHistoryHasNext: false, loadingMoreHistory: false, loginHistoryNextCursor: null,
  },
})

describe('アカウント設定のログイン履歴', () => {
  afterEach(async () => { await useNuxtApp().$i18n.setLocale('en') })

  it('サーバーの種別を読み取れている', () => {
    expect(TYPES).toContain('NEW_DEVICE_LOGIN')
    expect(TYPES.length).toBeGreaterThanOrEqual(15)
  })

  it('どの言語でも、種別を列挙名や訳のキーのまま出さない', async () => {
    for (const lang of ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const) {
      await useNuxtApp().$i18n.setLocale(lang)
      const labels = (await mount()).findAll('.p-tag').map((t) => t.text())
      expect(labels).toHaveLength(TYPES.length)
      expect(labels.filter((l) => !l || /^[A-Z_]+$/.test(l) || l.includes('login_history')), lang).toEqual([])
    }
  }, SLOW)

  it('失敗したログインは危険の色で出す', async () => {
    const tags = (await mount()).findAll('.p-tag')
    const danger = tags.filter((t) => t.classes().includes('p-tag-danger')).map((t) => t.text())
    expect(danger).toEqual(['Login Failure', 'WebAuthn Login Failure', 'Identity Verification Failed'])
  }, SLOW)
})
