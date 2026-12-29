// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref, watch } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import TeamDetailInfo from './TeamDetailInfo.vue'
import en from '~/locales/en/common.json'
import ja from '~/locales/ja/common.json'
import zh from '~/locales/zh/common.json'
import ko from '~/locales/ko/common.json'
import es from '~/locales/es/common.json'
import de from '~/locales/de/common.json'
import jaTeam from '~/locales/ja/team_sidebar.json'
import enTeam from '~/locales/en/team_sidebar.json'
import zhTeam from '~/locales/zh/team_sidebar.json'
import koTeam from '~/locales/ko/team_sidebar.json'
import esTeam from '~/locales/es/team_sidebar.json'
import deTeam from '~/locales/de/team_sidebar.json'

// CMP-261124-0159 AC-0159-60 / 60b / 60c: 公開範囲の変更（事前問い合わせ → 確認 → PATCH）。
const messages = { ja: { ...ja, ...jaTeam }, en: { ...en, ...enTeam }, zh: { ...zh, ...zhTeam }, ko: { ...ko, ...koTeam }, es: { ...es, ...esTeam }, de: { ...de, ...deTeam } }
// createI18n は messages の値を書き換える（AST 化）ため、期待文言は t() / 生 JSON の複製で取る。
// vite の i18n 変換で import した JSON は AST 化されているため、生 JSON はファイルから読む。
const load = (l: string): Record<string, unknown> => JSON.parse(readFileSync(resolve('app/locales', l, 'common.json'), 'utf-8'))
const membersOnlyLabel = (l: string) => (load(l).team_visibility as { MEMBERS_AND_ABOVE: string }).MEMBERS_AND_ABOVE
const t = (key: string) => key.split('.').reduce<unknown>((o, k) => (o as Record<string, unknown>)[k], load('en')) as string
const mocks = vi.hoisted(() => ({
  preview: vi.fn(),
  updateTeam: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  handleApiError: vi.fn(),
  open: false,
}))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => ({ getVisibilityChangePreview: mocks.preview, updateTeam: mocks.updateTeam }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: mocks.success, error: mocks.error }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.mock('~/composables/useMatchingApi', () => ({ useMatchingApi: () => ({ getPrefectures: vi.fn().mockResolvedValue({ data: [] }), getCities: vi.fn() }) }))
// CMP-261010-1127: 基本情報がサポーター受け入れのスイッチのためにゲート（useExtendedScopeOpen）を読む。既定は閉鎖で、
// 範囲外（ファイル共有・サイネージ）の注意書きの出し分け（陣 A4-7 T12）だけ mocks.open で切り替える
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed } = await import('vue')
  return { useExtendedScopeOpen: () => computed(() => mocks.open) }
})
vi.stubGlobal('useTeamApi', () => ({ getVisibilityChangePreview: mocks.preview, updateTeam: mocks.updateTeam }))
vi.stubGlobal('useNotification', () => ({ success: mocks.success, error: mocks.error }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError }))
vi.stubGlobal('useMatchingApi', () => ({ getPrefectures: vi.fn().mockResolvedValue({ data: [] }), getCities: vi.fn() }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('onMounted', onMounted)

const previewOf = (over: Record<string, unknown> = {}) => ({
  data: {
    currentVisibility: 'PUBLIC',
    targetVisibility: 'MEMBERS_AND_ABOVE',
    requiresConfirmation: true,
    supportersToRemove: 3,
    guestsToRemove: 2,
    pendingApplicationsToReject: 1,
    supporterInviteTokensToRevoke: 4,
    version: 7,
    ...over,
  },
})

async function mountInfo(over: Record<string, unknown> = {}, locale: keyof typeof messages = 'en') {
  const wrapper = mount(TeamDetailInfo, {
    props: {
      teamId: 'team-a', name: 'A', nameKana: null, nickname1: null, nickname2: null, template: 'CLUB', templateLabel: 'Club',
      prefecture: null, city: null, prefectureCode: null, cityCode: null, visibility: 'PUBLIC', visibilityLabel: 'Public',
      memberCount: 1, teamFriendCount: 0, supporterCount: 0, supporterEnabled: true, description: null, isAdmin: true,
      canEditVisibility: true, mapEmbedUrl: null, timezone: 'Asia/Tokyo', version: 7, reloadDetail: async () => 'ok' as const, ...over,
    },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages })],
      stubs: {
        TeamExtendedProfileDisplay: true,
        InputText: true,
        Dialog: { props: ['visible'], template: '<section v-if="visible" data-testid="team-visibility-confirm-dialog"><slot /><slot name="footer" /></section>' },
        Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
        Select: {
          props: ['options', 'modelValue'],
          emits: ['update:modelValue'],
          template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><option v-for="o in options" :key="o.value" :value="o.value">{{ o.label }}</option></select>',
        },
      },
    },
  })
  await flushPromises()
  return wrapper
}
async function choose(wrapper: Awaited<ReturnType<typeof mountInfo>>, value: string) {
  await wrapper.find('[data-testid="team-visibility-select"]').setValue(value)
  await flushPromises()
}

describe('公開範囲の変更 UI（AC-0159-60）', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })

  it('canEditVisibility が false なら Select と保存ボタンを出さない', async () => {
    const wrapper = await mountInfo({ canEditVisibility: false })
    expect(wrapper.find('[data-testid="team-visibility-select"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="team-visibility-save"]').exists()).toBe(false)
  })

  it('現在値と同じなら保存ボタンは無効', async () => {
    const wrapper = await mountInfo()
    expect(wrapper.find('[data-testid="team-visibility-save"]').attributes('disabled')).toBeDefined()
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)('%s の選択肢が「メンバー限定」相当の訳になる', async (locale) => {
    const wrapper = await mountInfo({}, locale)
    const labels = wrapper.findAll('option').map(o => o.text())
    expect(labels).toContain(membersOnlyLabel(locale))
    expect(membersOnlyLabel(locale)).not.toMatch(/以上|and above|及以上|이상|superiores|und höher/)
  })

  it('メンバー限定を選んで保存すると人数つきの確認が出て、キャンセルでは PATCH を送らない', async () => {
    mocks.preview.mockResolvedValue(previewOf())
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    expect(mocks.preview).toHaveBeenCalledWith('team-a', 'MEMBERS_AND_ABOVE')
    const counts = wrapper.find('[data-testid="team-visibility-confirm-counts"]').text()
    expect(counts).toContain('3 supporter')
    expect(counts).toContain('2 guest')
    await wrapper.find('[data-testid="team-visibility-confirm-cancel"]').trigger('click')
    await flushPromises()
    expect(mocks.updateTeam).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="team-visibility-confirm-dialog"]').exists()).toBe(false)
  })

  it('確認ダイアログで「やめる」を押すと、選択欄も確定済みの値に戻る（ALIC-5）', async () => {
    mocks.preview.mockResolvedValue(previewOf())
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="team-visibility-confirm-cancel"]').trigger('click')
    await flushPromises()
    expect((wrapper.find('[data-testid="team-visibility-select"]').element as HTMLSelectElement).value).toBe('PUBLIC')
    expect(wrapper.find('[data-testid="team-visibility-save"]').attributes('disabled')).toBeDefined()
  })

  it('了承すると confirmSupporterRemoval と事前問い合わせの version で PATCH し、応答を親へ渡し実数のトーストを出す', async () => {
    mocks.preview.mockResolvedValue(previewOf())
    const saved = { id: 'team-a', visibility: { visibility: 'MEMBERS_AND_ABOVE' }, visibilityTransition: { removedSupporters: 5, removedGuests: 2, rejectedApplications: 1, revokedSupporterInviteTokens: 4 } }
    mocks.updateTeam.mockResolvedValue({ data: saved })
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="team-visibility-confirm-ok"]').trigger('click')
    await flushPromises()
    expect(mocks.updateTeam).toHaveBeenCalledWith('team-a', { visibility: 'MEMBERS_AND_ABOVE', version: 7, confirmSupporterRemoval: true })
    expect(wrapper.emitted('updated:team')?.[0]).toEqual([saved])
    expect(mocks.success).toHaveBeenCalledWith('Visibility changed (5 supporter(s) and 2 guest(s) removed)')
  })

  it('確認が要らない変更（メンバー限定以外への変更）は確認なしで version 付きの PATCH を送る', async () => {
    mocks.preview.mockResolvedValue(previewOf({ requiresConfirmation: false, targetVisibility: 'GUESTS_AND_ABOVE', supportersToRemove: 0, guestsToRemove: 0, pendingApplicationsToReject: 0, supporterInviteTokensToRevoke: 0 }))
    mocks.updateTeam.mockResolvedValue({ data: { id: 'team-a', visibilityTransition: null } })
    const wrapper = await mountInfo()
    await choose(wrapper, 'GUESTS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="team-visibility-confirm-dialog"]').exists()).toBe(false)
    expect(mocks.updateTeam).toHaveBeenCalledWith('team-a', { visibility: 'GUESTS_AND_ABOVE', version: 7 })
  })
})

describe('問い合わせ対象の固定と注意書き（検分指摘）', () => {
  beforeEach(() => vi.clearAllMocks())

  it('問い合わせ〜確認の間は Select が固定され、PATCH は問い合わせの対象で送る', async () => {
    mocks.preview.mockResolvedValue(previewOf())
    mocks.updateTeam.mockResolvedValue({ data: { id: 'team-a', visibilityTransition: null } })
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="team-visibility-select"]').attributes('disabled')).toBeDefined()
    await wrapper.find('[data-testid="team-visibility-confirm-ok"]').trigger('click')
    await flushPromises()
    expect(mocks.updateTeam).toHaveBeenCalledWith('team-a', expect.objectContaining({ visibility: 'MEMBERS_AND_ABOVE', version: 7 }))
  })

  it('選択が問い合わせの対象と変わったら結果を破棄し、確認ダイアログを閉じて PATCH しない', async () => {
    mocks.preview.mockResolvedValue(previewOf())
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    const el = wrapper.find('[data-testid="team-visibility-select"]').element as HTMLSelectElement
    el.value = 'GUESTS_AND_ABOVE'
    el.dispatchEvent(new Event('change'))
    await flushPromises()
    expect(wrapper.find('[data-testid="team-visibility-confirm-dialog"]').exists()).toBe(false)
    expect(mocks.updateTeam).not.toHaveBeenCalled()
  })

  it('開放中の確認ダイアログには人数にかかわらず共有リンク・サイネージのトークン無効化の注意書きを出す', async () => {
    mocks.open = true
    try {
      mocks.preview.mockResolvedValue(previewOf({ supportersToRemove: 0, guestsToRemove: 0, pendingApplicationsToReject: 0, supporterInviteTokensToRevoke: 0 }))
      const wrapper = await mountInfo()
      await choose(wrapper, 'MEMBERS_AND_ABOVE')
      await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-testid="team-visibility-confirm-tokens-notice"]').text()).toBe(t('team_visibility.confirmMembersOnly.tokensNotice'))
    } finally {
      mocks.open = false
    }
  })

  // 陣 A4-7 T12（CMP-261217-2355）: 注意書きは範囲外（ファイル共有・サイネージ）だけの説明なので、閉鎖中・未取得・取得失敗
  // （useExtendedScopeOpen が false）では出さない。確認ダイアログ自体と人数の文は従来どおり出す。
  it.each(['ja', 'en'] as const)('%s: 閉鎖中の確認ダイアログには範囲外のトークン無効化の注意書きを出さない', async (locale) => {
    mocks.preview.mockResolvedValue(previewOf({ supportersToRemove: 0, guestsToRemove: 0, pendingApplicationsToReject: 0, supporterInviteTokensToRevoke: 0 }))
    const wrapper = await mountInfo({}, locale)
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    const dialog = wrapper.find('[data-testid="team-visibility-confirm-dialog"]')
    expect(dialog.exists()).toBe(true)
    expect(wrapper.find('[data-testid="team-visibility-confirm-counts"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="team-visibility-confirm-tokens-notice"]').exists()).toBe(false)
    if (locale === 'ja') {
      expect(dialog.text()).not.toContain('ファイル共有')
      expect(dialog.text()).not.toContain('サイネージ')
    }
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)('%s に注意書きの訳がある', (locale) => {
    expect(((load(locale).team_visibility as { confirmMembersOnly: { tokensNotice?: string } }).confirmMembersOnly.tokensNotice ?? '').length).toBeGreaterThan(0)
  })
})

describe('人数 0 の確認と非公開時のサポーター設定（AC-0159-60b）', () => {
  beforeEach(() => vi.clearAllMocks())

  it('人数がすべて 0 でも確認を出し、bodyNone の文言で、了承しないと PATCH しない', async () => {
    mocks.preview.mockResolvedValue(previewOf({ supportersToRemove: 0, guestsToRemove: 0, pendingApplicationsToReject: 0, supporterInviteTokensToRevoke: 0 }))
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="team-visibility-confirm-counts"]').text()).toBe(t('team_visibility.confirmMembersOnly.bodyNone'))
    expect(mocks.updateTeam).not.toHaveBeenCalled()
  })

  it('メンバー限定の間はサポーター設定が無効である旨を出し、公開側では出さない', async () => {
    const closed = await mountInfo({ visibility: 'MEMBERS_AND_ABOVE' })
    expect(closed.find('[data-testid="team-supporter-setting-inactive"]').text()).toBe(t('team_visibility.supporterSettingInactive'))
    const open = await mountInfo()
    expect(open.find('[data-testid="team-supporter-setting-inactive"]').exists()).toBe(false)
  })
})

describe('409 の分岐（AC-0159-60c）', () => {
  beforeEach(() => vi.clearAllMocks())

  async function confirmed() {
    mocks.preview.mockResolvedValue(previewOf())
    const wrapper = await mountInfo()
    await choose(wrapper, 'MEMBERS_AND_ABOVE')
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    return wrapper
  }

  it('楽観ロック競合の 409 は conflictReload を出し、再取得を依頼して事前問い合わせからやり直せる（再送しない）', async () => {
    mocks.updateTeam.mockRejectedValueOnce({ statusCode: 409, data: { error: { code: 'COMMON_409' } } })
    const wrapper = await confirmed()
    await wrapper.find('[data-testid="team-visibility-confirm-ok"]').trigger('click')
    await flushPromises()
    expect(mocks.error).toHaveBeenCalledWith(t('team_visibility.conflictReload'))
    expect(wrapper.emitted('reload-requested')).toHaveLength(1)
    expect(mocks.updateTeam).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-testid="team-visibility-confirm-dialog"]').exists()).toBe(false)
    // やり直し: もう一度保存すると事前問い合わせから走る
    mocks.preview.mockResolvedValue(previewOf({ version: 8 }))
    await wrapper.find('[data-testid="team-visibility-save"]').trigger('click')
    await flushPromises()
    expect(mocks.preview).toHaveBeenCalledTimes(2)
  })

  it('TEAM_074 の 409 は confirmRequired を出す', async () => {
    mocks.updateTeam.mockRejectedValueOnce({ statusCode: 409, data: { error: { code: 'TEAM_074' } } })
    const wrapper = await confirmed()
    await wrapper.find('[data-testid="team-visibility-confirm-ok"]').trigger('click')
    await flushPromises()
    expect(mocks.error).toHaveBeenCalledWith(t('team_visibility.confirmRequired'))
    expect(wrapper.emitted('reload-requested')).toBeUndefined()
  })
})


describe('チーム詳細の翻訳', () => {
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)('%s で固定文言と人数を表示し、保存値を保持する', async (locale) => {
    const wrapper = await mountInfo({ name: '日本語の団体名', description: '自由記述', memberCount: 1, teamFriendCount: 2, supporterCount: 0 }, locale)
    const text = wrapper.text()
    const i18n = createI18n({ legacy: false, locale, fallbackLocale: false, messages })
    expect(text).toContain(i18n.global.t('teamDetail.name'))
    expect(text).toContain(i18n.global.t('teamDetail.unset'))
    expect(text).toContain(i18n.global.t('teamDetail.peopleCount', { count: 1 }, 1))
    expect(text).toContain(i18n.global.t('teamDetail.peopleCount', { count: 0 }, 0))
    expect(text).toContain(i18n.global.t('teamDetail.teamsCount', { count: 2 }, 2))
    expect(text).toContain('日本語の団体名')
    expect(text).toContain('自由記述')
    expect(text).not.toContain('teamDetail.')
  })
})
