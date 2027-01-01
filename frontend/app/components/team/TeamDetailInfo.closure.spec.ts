// @vitest-environment happy-dom
// S9（陣 A4-7 T8b。CMP-261217-2355）: チーム基本情報のタイムゾーン・地図の文言は、予約・店舗を前提にしない。予約の補足は開放中だけ。
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref, watch } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import TeamDetailInfo from './TeamDetailInfo.vue'

const mocks = vi.hoisted(() => ({ open: false, updateTeam: vi.fn(), success: vi.fn() }))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => ({ updateTeam: mocks.updateTeam }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: mocks.success, error: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: vi.fn() }) }))
vi.mock('~/composables/useMatchingApi', () => ({ useMatchingApi: () => ({ getPrefectures: vi.fn().mockResolvedValue({ data: [] }), getCities: vi.fn() }) }))
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed: c } = await import('vue')
  return { useExtendedScopeOpen: () => c(() => mocks.open) }
})
vi.stubGlobal('useTeamApi', () => ({ updateTeam: mocks.updateTeam }))
vi.stubGlobal('useNotification', () => ({ success: mocks.success, error: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: vi.fn() }))
vi.stubGlobal('useMatchingApi', () => ({ getPrefectures: vi.fn().mockResolvedValue({ data: [] }), getCities: vi.fn() }))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('onMounted', onMounted)

const load = (l: string) => JSON.parse(readFileSync(resolve('app/locales', l, 'common.json'), 'utf-8')) as {
  team: { mapEmbedUrlLabel: string; mapEmbedUrlSaved: string; timezone: Record<string, string>; regionCode: Record<string, string> }
}

async function mountInfo(locale: 'ja' | 'en' | 'zh' | 'ko' | 'es' | 'de' = 'ja') {
  const wrapper = mount(TeamDetailInfo, {
    props: {
      teamId: 'team-a', name: 'A', nameKana: null, nickname1: null, nickname2: null, template: 'CLUB', templateLabel: 'Club',
      prefecture: null, city: null, prefectureCode: null, cityCode: null, visibility: 'PUBLIC', visibilityLabel: 'Public',
      memberCount: 1, teamFriendCount: 0, supporterCount: 0, supporterEnabled: true, description: null, isAdmin: true,
      canEditVisibility: false, mapEmbedUrl: null, timezone: 'Asia/Tokyo', version: 7, reloadDetail: async () => 'ok' as const,
    },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { ja: load('ja'), en: load('en'), zh: load('zh'), ko: load('ko'), es: load('es'), de: load('de') } })],
      stubs: { TeamExtendedProfileDisplay: true, InputText: true, Dialog: true, Button: true, Select: true },
    },
  })
  await flushPromises()
  return wrapper
}

describe('チーム基本情報の文言（S9）', () => {
  beforeEach(() => { mocks.open = false })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)('%s: タイムゾーンと地図の 2 項目を閉鎖中も出し、予約の補足は出さない', async (locale) => {
    const team = load(locale).team
    const wrapper = await mountInfo(locale)
    expect(wrapper.text()).toContain(team.timezone.label!)
    expect(wrapper.text()).toContain(team.timezone.help!)
    expect(wrapper.text()).toContain(team.mapEmbedUrlLabel)
    expect(team.timezone.helpReservation).toBeTruthy()
    expect(wrapper.text()).not.toContain(team.timezone.helpReservation!)
  })

  it('閉鎖中の日本語の画面に「予約」「店舗」が無い', async () => {
    const wrapper = await mountInfo()
    expect(wrapper.text()).not.toMatch(/予約|店舗/)
    const team = load('ja').team
    expect(team.timezone.label).toBe('チームのタイムゾーン')
    expect(team.timezone.help).toBe('活動記録の集計など、チームの時刻の解釈に使う IANA タイムゾーンです。')
    expect(team.timezone.saved).toBe('タイムゾーンを保存しました')
    expect(team.mapEmbedUrlLabel).toBe('地図（Google Maps 埋め込み URL）')
    expect(team.mapEmbedUrlSaved).toBe('地図 URL を保存しました')
  })

  // 陣 A4-7 T15: 「札立て」は範囲外の募集（recruitment）の言葉。閉鎖中・未取得・取得失敗は札立てに触れない注記にする
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'] as const)('%s: 閉鎖中の所在地の注記は札立てに触れない閉鎖用の文言', async (locale) => {
    const region = load(locale).team.regionCode
    const wrapper = await mountInfo(locale)
    const note = wrapper.get('[data-testid="team-region-code-section"] p').text()
    expect(region.help_closed).toBeTruthy()
    expect(note).toBe(region.help_closed)
    expect(note).not.toBe(region.help)
  })

  it('閉鎖中の日本語の所在地の注記に「札立て」が無い', async () => {
    const wrapper = await mountInfo()
    expect(wrapper.get('[data-testid="team-region-code-section"]').text()).not.toContain('札立て')
  })

  it.each(['ja', 'en'] as const)('%s: 開放中の所在地の注記は従来どおり', async (locale) => {
    mocks.open = true
    const region = load(locale).team.regionCode
    const wrapper = await mountInfo(locale)
    expect(wrapper.get('[data-testid="team-region-code-section"] p').text()).toBe(region.help)
  })

  it('開放中だけ予約の補足を出す', async () => {
    mocks.open = true
    const wrapper = await mountInfo()
    expect(wrapper.text()).toContain('予約枠の開始・終了時刻の解釈にも使います。')
  })
})
