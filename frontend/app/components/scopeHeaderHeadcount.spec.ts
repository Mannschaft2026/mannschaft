import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import type { TeamResponse } from '~/types/team'
import type { OrgDetail } from '~/composables/useOrgDetail'
import type { FollowUiStatus } from '~/composables/useFollowSelfStatus'
import type { JoinRequestUiStatus } from '~/composables/useJoinRequestApi'
import TeamPageHeader from '~/components/team/TeamPageHeader.vue'
import OrgPageHeader from '~/components/organization/OrgPageHeader.vue'
import FavoriteToggleButton from '~/components/favorites/FavoriteToggleButton.vue'
import { useFeatureFlagStore } from '~/stores/featureFlags'

// 先行リリースの閉鎖は開（フォロー・サポーターは範囲外機能。従来の期待を保つ。閉鎖中は scopeHeaderFollow.closure.spec.ts）。
beforeEach(() => {
  useFeatureFlagStore().closureState = 'open'
})

/**
 * チーム・組織ヘッダの人数表示（メンバー／サポーター）の試練（CMP-261004-1943）。
 *
 * - AC-13: 0 は「0」、値が欠落/null は「—」、supporterEnabled=false ならサポーター欄を出さない。
 *   メンバー数も同じ規則（0→「0」、欠落→「—」）で固定する。
 * - AC-14: 「メンバー」「サポーター」「人」の直書きをやめ、実際のロケール辞書
 *   （app/locales/{ja,en,zh,ko,es,de}/common.json）のキーで6言語描画する。
 *
 * キー（推奨・本試練で確定）: `common.scopeShell.memberCount` / `common.scopeShell.supporterCount`。
 * 値は `{count}` を含む文。en/es/de は単数・複数の2形、ja/zh/ko は単一形とする。
 * ヘッダは数値で複数形を選び、未取得は「—」を名前付き補間して描画する（`<strong>` 等で囲むのは自由。比較は空白正規化した textContent）。
 *
 * 欄の特定: メンバー欄 `data-testid="scope-header-member-count"`、
 * サポーター欄 `data-testid="scope-header-supporter-count"`（どちらも新設）。
 */

const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Locale = typeof LOCALES[number]
const KEY_MEMBER = 'memberCount'
const KEY_SUPPORTER = 'supporterCount'
const MISSING = '—'

type Dict = Record<string, unknown>

function loadScopeShell(locale: Locale): Dict {
  const file = resolve(process.cwd(), `app/locales/${locale}/common.json`)
  const json = JSON.parse(readFileSync(file, 'utf8')) as { common?: { scopeShell?: Dict } }
  return json.common?.scopeShell ?? {}
}

function messageOf(locale: Locale, key: string): string {
  const value = loadScopeShell(locale)[key]
  expect(typeof value, `${locale}/common.json に common.scopeShell.${key} が無い`).toBe('string')
  return value as string
}

// vue-i18n の 2 択複数形（`単数 | 複数`）。単数形は count=1 のときだけ。「—」等の非数は複数形側。
function expected(locale: Locale, key: string, count: string): string {
  const forms = messageOf(locale, key).split('|').map(f => f.trim())
  const form = forms.length === 2 && count === '1' ? forms[0]! : forms[forms.length - 1]!
  return normalize(form.replace(/\{\s*count\s*\}/g, count))
}

function normalize(text: string): string {
  return text.replace(/\s+/g, ' ').trim()
}

const stubs = {
  ProfileHeader: { template: '<div><slot /></div>' },
  FavoriteToggleButton: true,
  RoleBadge: true,
  Tag: true,
  Menu: { props: ['model'], template: '<div />' },
  BroadcastWizard: true,
  Button: {
    props: ['label', 'loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>',
  },
}

interface Counts {
  memberCount?: number | null
  supporterCount?: number | null
  supporterEnabled?: boolean
}

// 状態はヘッダ props のリテラル union のまま渡す（string に広げると props の型に合わない）
const followStatus: FollowUiStatus = 'NONE'
const joinRequestStatus: JoinRequestUiStatus = 'UNKNOWN'
const commonProps = {
  roleName: null,
  isAdmin: false,
  isAdminOrDeputy: false,
  followStatus,
  followLoading: false,
  followPermissionSyncError: false,
  joinRequestStatus,
  joinRequestLoading: false,
}

async function mountTeam(c: Counts, numericId: number | null = 1) {
  const team = {
    id: 'team-a',
    ...(numericId !== null ? { numericId } : {}),
    slug: 'team-a',
    visibility: { visibility: 'PUBLIC', supporterEnabled: c.supporterEnabled ?? true },
    metadata: 'memberCount' in c ? { memberCount: c.memberCount } : {},
    social: 'supporterCount' in c ? { supporterCount: c.supporterCount } : {},
    location: { template: 'default' },
  } as unknown as TeamResponse
  const wrapper = await mountSuspended(TeamPageHeader, {
    props: { ...commonProps, team, displayName: 'チームA', templateLabel: {} },
    global: { stubs },
  })
  // 試練修繕: jsdom は cookie 未設定のため detectBrowserLanguage が navigator.language
  // （既定 en-US）から初期ロケールを決める。かつ i18n は global composer（テストファイル内で
  // 共有）のため、別テストの AC-14 ロケール切替の残骸が後続テストの既定ロケールへ漏れる。
  // AC-13 系は「0/—/supporterEnabled のロジック」を見る試験であり言語に依存しないため、
  // 判定ロジックを緩めずに基準ロケールを nuxt.config の defaultLocale（ja）へ明示的に固定する
  // （実測の env 既定値に期待値を合わせる対処ではなく、既定ロケールへ確定させる根治）。
  await switchLocale(wrapper, 'ja')
  return wrapper
}

async function mountOrg(c: Counts, numericId: number | null = 1) {
  const org = {
    id: 'org-a',
    ...(numericId !== null ? { numericId } : {}),
    basicInfo: { name: '組織A' },
    visibility: { visibility: 'PUBLIC', supporterEnabled: c.supporterEnabled ?? true },
    metadata: 'memberCount' in c ? { memberCount: c.memberCount } : {},
    social: 'supporterCount' in c ? { supporterCount: c.supporterCount } : {},
  } as unknown as OrgDetail
  const wrapper = await mountSuspended(OrgPageHeader, {
    props: { ...commonProps, org, orgId: 'org-a', ancestors: [] },
    global: { stubs },
  })
  // mountTeam と同様に基準ロケールを明示的に固定する（上のコメント参照）。
  await switchLocale(wrapper, 'ja')
  return wrapper
}

const HEADERS = [
  ['TeamPageHeader', mountTeam],
  ['OrgPageHeader', mountOrg],
] as const

describe.each(HEADERS)('%s のお気に入り識別子', (_name, mount) => {
  it('公開 slug と異なる数値 ID を文字列で渡す', async () => {
    const wrapper = await mount({}, 42)

    expect(wrapper.getComponent(FavoriteToggleButton).props('entityId')).toBe('42')
  })

  it('数値 ID が欠落していればお気に入りボタンを描画しない', async () => {
    const wrapper = await mount({}, null)

    expect(wrapper.findComponent(FavoriteToggleButton).exists()).toBe(false)
  })
})

function memberEl(wrapper: VueWrapper) {
  return wrapper.find('[data-testid="scope-header-member-count"]')
}
function supporterEl(wrapper: VueWrapper) {
  return wrapper.find('[data-testid="scope-header-supporter-count"]')
}

async function switchLocale(wrapper: VueWrapper, locale: Locale) {
  const i18n = wrapper.vm.$i18n as { locale: string, setLocale?: (l: string) => Promise<void> }
  if (i18n.setLocale) await i18n.setLocale(locale)
  else i18n.locale = locale
  for (let i = 0; i < 5; i++) await wrapper.vm.$nextTick()
}

describe('ロケール辞書に人数表示のキーがある（AC-14・CMP-261004-1943）', () => {
  it.each(LOCALES)('%s: common.scopeShell.memberCount / supporterCount が {count} を含む文字列である', (locale) => {
    for (const key of [KEY_MEMBER, KEY_SUPPORTER]) {
      const msg = messageOf(locale, key)
      expect(msg).toMatch(/\{\s*count\s*\}/)
      // 単複の区別が無い言語（ja/zh/ko）は単一形。en/es/de は 2 択複数形（`|` 1 個まで）
      expect(msg.split('|').length).toBeLessThanOrEqual(2)
      if (['ja', 'zh', 'ko'].includes(locale)) expect(msg).not.toContain('|')
    }
  })

  it('en の人数表示キーに日本語（メンバー・サポーター・人）が含まれない', () => {
    for (const key of [KEY_MEMBER, KEY_SUPPORTER]) {
      expect(messageOf('en', key)).not.toMatch(/メンバー|サポーター|人/)
    }
  })
})

const PLURAL_CASES: Array<[Locale, string, string, string, string]> = [
  ['en', 'member', 'members', 'supporter', 'supporters'],
  ['es', 'miembro', 'miembros', 'seguidor', 'seguidores'],
  ['de', 'Mitglied', 'Mitglieder', 'Unterstützer', 'Unterstützer'],
]

describe.each(HEADERS)('%s の人数の単複形（CMP-261010-1131）', (_name, mount) => {
  it.each(PLURAL_CASES)('%s: 0/1/2/null/未取得を正しく描画する', async (locale, memberOne, memberMany, supporterOne, supporterMany) => {
    for (const count of [0, 1, 2, null, undefined]) {
      const wrapper = await mount({ memberCount: count, supporterCount: count })
      try {
        await switchLocale(wrapper, locale)
        const display = count ?? MISSING
        expect(normalize(memberEl(wrapper).text())).toBe(`${display} ${count === 1 ? memberOne : memberMany}`)
        expect(normalize(supporterEl(wrapper).text())).toBe(`${display} ${count === 1 ? supporterOne : supporterMany}`)
      }
      finally {
        await switchLocale(wrapper, 'ja')
        wrapper.unmount()
      }
    }
  }, 300000)

  it.each([
    ['ja', 'メンバー 1人', 'サポーター 1人'],
    ['zh', '成员 1 人', '支持者 1 人'],
    ['ko', '멤버 1명', '서포터 1명'],
  ] as const)('%s: 単複を区別しない言語の1人表示を維持する', async (locale, member, supporter) => {
    const wrapper = await mount({ memberCount: 1, supporterCount: 1 })
    try {
      await switchLocale(wrapper, locale)
      expect(normalize(memberEl(wrapper).text())).toBe(member)
      expect(normalize(supporterEl(wrapper).text())).toBe(supporter)
    }
    finally {
      await switchLocale(wrapper, 'ja')
      wrapper.unmount()
    }
  }, 300000)
})

describe.each(HEADERS)('%s の人数表示（AC-13・CMP-261004-1943）', (_name, mount) => {
  // mountTeam/mountOrg が既定ロケールを 'ja'（nuxt.config の defaultLocale）に明示固定している。
  const DEFAULT_LOCALE: Locale = 'ja'

  it('AC-13: サポーター 0 は「0」で表示する', async () => {
    const wrapper = await mount({ memberCount: 3, supporterCount: 0 })
    expect(normalize(supporterEl(wrapper).text())).toBe(expected(DEFAULT_LOCALE, KEY_SUPPORTER, '0'))
  })

  it('AC-13: サポーター数が欠落していれば「—」で表示する', async () => {
    const wrapper = await mount({ memberCount: 3 })
    expect(normalize(supporterEl(wrapper).text())).toBe(expected(DEFAULT_LOCALE, KEY_SUPPORTER, MISSING))
  })

  it('AC-13: サポーター数が null なら「—」で表示する', async () => {
    const wrapper = await mount({ memberCount: 3, supporterCount: null })
    expect(normalize(supporterEl(wrapper).text())).toBe(expected(DEFAULT_LOCALE, KEY_SUPPORTER, MISSING))
  })

  it('AC-13: supporterEnabled=false ならサポーター欄を出さない（メンバー欄は出る）', async () => {
    const wrapper = await mount({ memberCount: 3, supporterCount: 2, supporterEnabled: false })
    expect(supporterEl(wrapper).exists()).toBe(false)
    expect(memberEl(wrapper).exists()).toBe(true)
  })

  it('AC-13: メンバー 0 は「0」で表示する', async () => {
    const wrapper = await mount({ memberCount: 0, supporterCount: 0 })
    expect(normalize(memberEl(wrapper).text())).toBe(expected(DEFAULT_LOCALE, KEY_MEMBER, '0'))
  })

  it('AC-13: メンバー数が欠落していれば「—」で表示する', async () => {
    const wrapper = await mount({ supporterCount: 0 })
    expect(normalize(memberEl(wrapper).text())).toBe(expected(DEFAULT_LOCALE, KEY_MEMBER, MISSING))
  })

  // 試練修繕: 6言語分のロケール JSON を初回切替ごとに lazy import するため、この vitest(nuxt
  // 環境) ではコールド状態で 60000ms を超えうる（実測: 環境負荷により 'zh'/'ko' 付近で変動）。
  // 60000ms で打ち切られると finally のロケール復帰が間に合わず、後続（OrgPageHeader）の
  // describe.each へ途中ロケールが漏れて無関係な AC-13 を落とす。これはロジックの緩和ではなく
  // 同一ロケール切替処理の実測コストに合わせた待ち時間の是正のため、ここで延長する。
  it('AC-14: 6言語それぞれ実際の辞書の文言で人数を描画し、en では日本語が出ない', async () => {
    const wrapper = await mount({ memberCount: 3, supporterCount: 7 })
    try {
      for (const locale of LOCALES) {
        await switchLocale(wrapper, locale)
        await vi.waitFor(() => {
          expect(normalize(memberEl(wrapper).text())).toBe(expected(locale, KEY_MEMBER, '3'))
          expect(normalize(supporterEl(wrapper).text())).toBe(expected(locale, KEY_SUPPORTER, '7'))
        }, { timeout: 15000 })
        if (locale === 'en') {
          const text = memberEl(wrapper).text() + supporterEl(wrapper).text()
          expect(text).not.toMatch(/メンバー|サポーター|人/)
        }
      }
    }
    finally {
      await switchLocale(wrapper, 'ja')
    }
  }, 300000)
})
