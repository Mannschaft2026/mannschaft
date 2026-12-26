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

/**
 * CMP-261010-1128 AC-1128-36（FE 試練）: 受け入れスイッチの注意書き（チーム）。
 * 限定公開（GUESTS_AND_ABOVE・SUPPORTERS_AND_ABOVE）のとき、スイッチの近くに
 * `[data-testid="team-supporter-restricted-entry-notice"]` で `scope_settings.supporter.restrictedEntryNoticeTeam`
 * （「受け入れると、閲覧できない人にもチーム名と申請の入口が表示されます。申請は承認が必要です」）を出す。
 * ON・OFF どちらでも出す。PUBLIC・MEMBERS_AND_ABOVE では出さない。
 * 以下はマウントの流儀を CMP-261010-1127 の spec から引き継いだ記述（部品の既存契約）:
 *
 * CMP-261010-1127: チームの基本情報の supporterEnabled のスイッチ（AC-1127-27・28・29・33・34・35）。
 *
 * 試練が定める部品の契約（実装はこれに合わせる）:
 * - 新しい props: `version: number | null`（`pages/teams/[slug]/info.vue` が `team.metadata.version` を渡す）と
 *   `reloadDetail: () => Promise<'ok'|'denied'|'failed'|'stale'>`（シェルの詳細だけを取り直す）。表示条件は既存の
 *   `canEditVisibility`（= シェルの canManageScope）。ゲートは `useExtendedScopeOpen()`。
 * - スイッチの保存は `useTeamApi().updateTeam(slug, { supporterEnabled, version })`。200 の後は `reloadDetail()`。
 * - 403 は `permissions-stale` を emit する。
 * - data-testid: `team-supporter-enabled-toggle`・`team-supporter-disable-confirm-dialog`・`team-supporter-disable-confirm`・
 *   `team-detail-reload-failed`・`team-detail-reload-retry`・`team-supporter-enabled-current`。
 * - 0159 の `team-supporter-setting-inactive`（TeamDetailInfo.visibility.spec.ts）と、その spec は変えない。
 */

const load = (l: string): Record<string, unknown> => JSON.parse(readFileSync(resolve('app/locales', l, 'common.json'), 'utf-8'))
function tr(key: string): string {
  const v = key.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), load('en'))
  if (typeof v !== 'string') throw new Error(`en/common.json に ${key} が無い`)
  return v
}

const mocks = vi.hoisted(() => ({
  preview: vi.fn(),
  updateTeam: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warn: vi.fn(),
  handleApiError: vi.fn(),
  gateOpen: { value: true },
}))
vi.mock('~/composables/useTeamApi', () => ({ useTeamApi: () => ({ getVisibilityChangePreview: mocks.preview, updateTeam: mocks.updateTeam }) }))
vi.mock('~/composables/useMatchingApi', () => ({ useMatchingApi: () => ({ getPrefectures: vi.fn().mockResolvedValue({ data: [] }), getCities: vi.fn() }) }))
// コンポーネントは Nuxt の自動 import 経由で composable を呼ぶため、モジュール側もモックする（stubGlobal だけでは差し替わらない）
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: mocks.success, error: mocks.error, warn: mocks.warn, info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed } = await import('vue')
  return { useExtendedScopeOpen: () => computed(() => mocks.gateOpen.value) }
})
vi.stubGlobal('useTeamApi', () => ({ getVisibilityChangePreview: mocks.preview, updateTeam: mocks.updateTeam }))
vi.stubGlobal('useNotification', () => ({ success: mocks.success, error: mocks.error, warn: mocks.warn, info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError }))
vi.stubGlobal('useMatchingApi', () => ({ getPrefectures: vi.fn().mockResolvedValue({ data: [] }), getCities: vi.fn() }))
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => mocks.gateOpen.value))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('onMounted', onMounted)

type ReloadResult = 'ok' | 'denied' | 'failed' | 'stale'

function mountInfo(over: Record<string, unknown> = {}, locale: 'en' | 'ja' = 'en') {
  const reloadDetail = (over.reloadDetail as (() => Promise<ReloadResult>) | undefined) ?? vi.fn(async (): Promise<ReloadResult> => 'ok')
  const wrapper = mount(TeamDetailInfo, {
    props: {
      teamId: 'team-a', name: 'A', nameKana: null, nickname1: null, nickname2: null, template: 'CLUB', templateLabel: 'Club',
      prefecture: null, city: null, prefectureCode: null, cityCode: null, visibility: 'PUBLIC', visibilityLabel: 'Public',
      memberCount: 1, teamFriendCount: 0, supporterCount: 2, supporterEnabled: true, description: null, isAdmin: true,
      canEditVisibility: true, mapEmbedUrl: null, timezone: 'Asia/Tokyo', version: 7, ...over, reloadDetail,
    },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { en, ja } as never })],
      stubs: {
        TeamExtendedProfileDisplay: true,
        InputText: true,
        Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
        Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
        Select: {
          props: ['options', 'modelValue', 'disabled'],
          emits: ['update:modelValue'],
          template: '<select :value="modelValue" :disabled="disabled" @change="$emit(\'update:modelValue\', $event.target.value)"><option v-for="o in options" :key="o.value" :value="o.value">{{ o.label }}</option></select>',
        },
        ToggleSwitch: {
          props: ['modelValue', 'disabled'],
          emits: ['update:modelValue'],
          template: '<input type="checkbox" :checked="modelValue" :disabled="disabled" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
        },
      },
    },
  })
  return { wrapper, reloadDetail }
}

const q = (id: string) => `[data-testid="${id}"]`

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.updateTeam.mockResolvedValue({ data: {} })
})

describe('AC-1128-36: 受け入れスイッチの注意書き（チーム）', () => {
  it.each(['GUESTS_AND_ABOVE', 'SUPPORTERS_AND_ABOVE'])('%s では ON・OFF とも注意書きを出す', async (visibility) => {
    for (const supporterEnabled of [true, false]) {
      const { wrapper } = mountInfo({ visibility, supporterEnabled })
      await flushPromises()
      expect(wrapper.find(q('team-supporter-enabled-toggle')).exists()).toBe(true)
      expect(wrapper.find(q('team-supporter-restricted-entry-notice')).text()).toBe(tr('scope_settings.supporter.restrictedEntryNoticeTeam'))
    }
  })

  it('ja でもその言語の文言で出し、PUBLIC・MEMBERS_AND_ABOVE では出さない', async () => {
    const { wrapper: jaWrapper } = mountInfo({ visibility: 'GUESTS_AND_ABOVE' }, 'ja')
    await flushPromises()
    const jaText = (JSON.parse(readFileSync(resolve('app/locales/ja/common.json'), 'utf-8')) as { scope_settings?: { supporter?: { restrictedEntryNoticeTeam?: string } } }).scope_settings?.supporter?.restrictedEntryNoticeTeam
    expect(typeof jaText).toBe('string')
    expect(jaWrapper.find(q('team-supporter-restricted-entry-notice')).text()).toBe(jaText)

    for (const visibility of ['PUBLIC', 'MEMBERS_AND_ABOVE']) {
      const { wrapper } = mountInfo({ visibility })
      await flushPromises()
      expect(wrapper.find(q('team-supporter-restricted-entry-notice')).exists(), visibility).toBe(false)
    }
  })
})
