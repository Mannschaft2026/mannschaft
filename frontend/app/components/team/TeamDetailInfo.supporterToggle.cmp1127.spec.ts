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
function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, data: code ? { error: { code } } : undefined })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.updateTeam.mockResolvedValue({ data: {} })
})

describe('AC-1127-28: スイッチ（チーム）', () => {
  it('OFF にする前に確認し、了承で {supporterEnabled:false, version}（props の version）を送って reloadDetail で取り直す', async () => {
    const { wrapper, reloadDetail } = mountInfo()
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(false)
    await flushPromises()
    expect(mocks.updateTeam).not.toHaveBeenCalled()
    expect(wrapper.find(q('team-supporter-disable-confirm-dialog')).text()).toContain(tr('scope_settings.supporter.disableConfirm.body'))
    await wrapper.find(q('team-supporter-disable-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateTeam).toHaveBeenCalledTimes(1)
    expect(mocks.updateTeam).toHaveBeenCalledWith('team-a', { supporterEnabled: false, version: 7 })
    expect(reloadDetail).toHaveBeenCalledTimes(1)
    expect(mocks.success).toHaveBeenCalledWith(tr('scope_settings.supporter.saved'))
  })

  it('ON にするときは確認なしで送る。version 0 は正しい版', async () => {
    const { wrapper } = mountInfo({ supporterEnabled: false, version: 0 })
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(mocks.updateTeam).toHaveBeenCalledWith('team-a', { supporterEnabled: true, version: 0 })
  })

  it('version が無ければ送らずにエラーを出す', async () => {
    const { wrapper } = mountInfo({ supporterEnabled: false, version: null })
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(mocks.updateTeam).not.toHaveBeenCalled()
    expect(mocks.error.mock.calls.flat()).toContain(tr('scope_settings.versionMissing'))
  })

  it('409 は競合のトーストを出して reloadDetail で取り直す', async () => {
    mocks.updateTeam.mockRejectedValueOnce(apiError(409, 'COMMON_003'))
    const { wrapper, reloadDetail } = mountInfo({ supporterEnabled: false })
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(mocks.error.mock.calls.flat().concat(mocks.warn.mock.calls.flat())).toContain(tr('scope_settings.conflictReload'))
    expect(reloadDetail).toHaveBeenCalledTimes(1)
  })
})

describe('AC-1127-27: 取り直しの失敗（チームのスイッチ）', () => {
  it('取り直しが failed なら文言を出してスイッチと公開範囲の欄を操作できなくし、再試行の ok で戻す', async () => {
    const reloadDetail = vi.fn<() => Promise<ReloadResult>>().mockResolvedValueOnce('failed').mockResolvedValueOnce('ok')
    const { wrapper } = mountInfo({ supporterEnabled: false, reloadDetail })
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(wrapper.find(q('team-detail-reload-failed')).text()).toContain(tr('scope_settings.savedButReloadFailed'))
    expect(wrapper.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    expect(wrapper.find(q('team-visibility-select')).attributes('disabled')).toBeDefined()
    await wrapper.find(q('team-detail-reload-retry')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('team-detail-reload-failed')).exists()).toBe(false)
    expect(wrapper.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
  })

  it('殿の補正 中-2: 取り直しが stale なら最新要求の ok まで編集禁止を保つ', async () => {
    const reloadDetail = vi.fn<() => Promise<ReloadResult>>().mockResolvedValueOnce('stale').mockResolvedValueOnce('ok')
    const { wrapper } = mountInfo({ supporterEnabled: false, reloadDetail })
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(wrapper.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    await wrapper.find(q('team-detail-reload-retry')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
  })
})

describe('AC-1127-29: ゲート × チームの公開範囲', () => {
  it('閉鎖・未取得・取得失敗ならスイッチを出さず、表示行は今のまま', async () => {
    mocks.gateOpen.value = false
    for (const visibility of ['PUBLIC', 'GUESTS_AND_ABOVE', 'SUPPORTERS_AND_ABOVE', 'MEMBERS_AND_ABOVE']) {
      const { wrapper } = mountInfo({ visibility })
      await flushPromises()
      expect(wrapper.find(q('team-supporter-enabled-toggle')).exists(), visibility).toBe(false)
      expect(wrapper.find(q('team-supporter-enabled-current')).text(), visibility).toBe(tr('scope_settings.supporter.enabled'))
    }
  })

  it('開放中・メンバー限定はスイッチを操作不可にして supporterSettingInactive を出す', async () => {
    const { wrapper } = mountInfo({ visibility: 'MEMBERS_AND_ABOVE' })
    await flushPromises()
    expect(wrapper.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    expect(wrapper.find(q('team-supporter-setting-inactive')).exists()).toBe(true)
  })

  it.each(['PUBLIC', 'GUESTS_AND_ABOVE', 'SUPPORTERS_AND_ABOVE'])('開放中・%s は設定権限があれば操作できる', async (visibility) => {
    const { wrapper } = mountInfo({ visibility })
    await flushPromises()
    expect(wrapper.find(q('team-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
  })
})

describe('AC-1127-33 / 34: 権限', () => {
  it('canEditVisibility（= canManageScope）が false ならスイッチを出さない', async () => {
    const { wrapper } = mountInfo({ canEditVisibility: false, isAdmin: true })
    await flushPromises()
    expect(wrapper.find(q('team-supporter-enabled-toggle')).exists()).toBe(false)
  })

  it('保存が 403 なら permissions-stale を emit し、取り直さない', async () => {
    mocks.updateTeam.mockRejectedValueOnce(apiError(403, 'COMMON_002'))
    const { wrapper, reloadDetail } = mountInfo({ supporterEnabled: false })
    await flushPromises()
    await wrapper.find(q('team-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(wrapper.emitted('permissions-stale')).toHaveLength(1)
    expect(mocks.error.mock.calls.flat()).toContain(tr('scope_settings.permissionLost'))
    expect(reloadDetail).not.toHaveBeenCalled()
  })
})

describe('AC-1127-35: 今回触る欄の直書き', () => {
  it('en 表示で「公開設定」「サポーター機能」「有効／無効」「◯人」が残らない', async () => {
    const { wrapper } = mountInfo()
    await flushPromises()
    expect(wrapper.text()).not.toMatch(/公開設定|サポーター機能|有効|無効|\d人/)
  })
})
