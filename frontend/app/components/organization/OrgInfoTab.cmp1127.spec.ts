// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref, toRef, watch } from 'vue'
import { createI18n, useI18n } from 'vue-i18n'
import OrgInfoTab from './OrgInfoTab.vue'
import type { OrgDetail } from '~/composables/useOrgDetail'
import en from '~/locales/en/common.json'
import ja from '~/locales/ja/common.json'

/**
 * CMP-261010-1127: 組織の基本情報タブの公開範囲の変更と supporterEnabled のスイッチ（AC-1127-25〜29・33・34・35）。
 *
 * 試練が定める部品の契約（実装はこれに合わせる。陣立て書 §3.2）:
 * - props: 既存の `org`・`isAdmin`・`ancestors` に加え、`canManageScope: boolean`（`me/permissions` の scopeAdminOrDeputy。
 *   SYSTEM_ADMIN 単独は false）と `reloadDetail: () => Promise<'ok'|'denied'|'failed'|'stale'>`（シェルの詳細だけを取り直す）。
 * - 先行リリースのゲートは `useExtendedScopeOpen()` で読む（閉鎖・未取得・取得失敗は false）。
 * - 保存は `useOrganizationApi().updateOrganization(slug, body)`。200 の後は応答で置き換えず `reloadDetail()` で取り直す。
 * - 403（権限を失った）は `permissions-stale` を emit する（親が権限を取り直し、編集欄が消える）。
 * - data-testid: `org-visibility-select`・`org-visibility-save`・`org-visibility-confirm-dialog`・`org-visibility-confirm`・
 *   `org-visibility-cancel`・`org-supporter-enabled-toggle`・`org-supporter-disable-confirm-dialog`・
 *   `org-supporter-disable-confirm`・`org-detail-reload-failed`（取り直しの失敗の表示）・`org-detail-reload-retry`・
 *   `org-member-count`・`org-supporter-enabled-current`。
 * - 文言は common.json の `scope_settings.*`（i18n の完全性は tests/unit/i18n/cmp1127-locale-completeness.spec.ts）。
 */

const load = (l: string): Record<string, unknown> => JSON.parse(readFileSync(resolve('app/locales', l, 'common.json'), 'utf-8'))
/** 生の en の訳（キーが無ければ失敗させる）。 */
function tr(key: string): string {
  const v = key.split('.').reduce<unknown>((o, k) => (o && typeof o === 'object' ? (o as Record<string, unknown>)[k] : undefined), load('en'))
  if (typeof v !== 'string') throw new Error(`en/common.json に ${key} が無い`)
  return v
}

const mocks = vi.hoisted(() => ({
  updateOrganization: vi.fn(),
  success: vi.fn(),
  error: vi.fn(),
  warn: vi.fn(),
  handleApiError: vi.fn(),
  gateOpen: { value: true },
}))
// コンポーネントは Nuxt の自動 import 経由で composable を呼ぶため、モジュール側もモックする（stubGlobal だけでは差し替わらない）
vi.mock('~/composables/useOrganizationApi', () => ({ useOrganizationApi: () => ({ updateOrganization: mocks.updateOrganization }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: mocks.success, error: mocks.error, warn: mocks.warn, info: vi.fn() }) }))
vi.mock('~/composables/useErrorHandler', () => ({ useErrorHandler: () => ({ handleApiError: mocks.handleApiError }) }))
vi.mock('~/composables/useRouteAvailability', async () => {
  const { computed } = await import('vue')
  return { useExtendedScopeOpen: () => computed(() => mocks.gateOpen.value) }
})
vi.stubGlobal('useOrganizationApi', () => ({ updateOrganization: mocks.updateOrganization }))
vi.stubGlobal('useNotification', () => ({ success: mocks.success, error: mocks.error, warn: mocks.warn, info: vi.fn() }))
vi.stubGlobal('useErrorHandler', () => ({ handleApiError: mocks.handleApiError }))
vi.stubGlobal('useExtendedScopeOpen', () => computed(() => mocks.gateOpen.value))
vi.stubGlobal('useI18n', useI18n)
vi.stubGlobal('ref', ref)
vi.stubGlobal('computed', computed)
vi.stubGlobal('watch', watch)
vi.stubGlobal('toRef', toRef)
vi.stubGlobal('onMounted', onMounted)

type ReloadResult = 'ok' | 'denied' | 'failed' | 'stale'

function orgOf(over: { visibility?: string, supporterEnabled?: boolean, version?: number | null, memberCount?: number } = {}) {
  const version = over.version === undefined ? 4 : over.version
  return {
    id: 'org-a',
    numericId: 1,
    basicInfo: { name: 'Org A' },
    location: {},
    visibility: { visibility: over.visibility ?? 'PUBLIC', supporterEnabled: over.supporterEnabled ?? true },
    metadata: version === null ? { memberCount: over.memberCount ?? 3 } : { version, memberCount: over.memberCount ?? 3 },
  } as OrgDetail
}

function mountTab(props: Record<string, unknown> = {}, locale: 'en' | 'ja' = 'en') {
  const reloadDetail = (props.reloadDetail as (() => Promise<ReloadResult>) | undefined) ?? vi.fn(async (): Promise<ReloadResult> => 'ok')
  const wrapper = mount(OrgInfoTab, {
    props: { org: orgOf(), isAdmin: true, ancestors: [], canManageScope: true, ...props, reloadDetail },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { en, ja } as never })],
      stubs: {
        OrgBasicInfoEditDialog: true,
        OrgExtendedProfileDisplay: true,
        NuxtLink: true,
        Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' },
        Button: { props: ['label', 'disabled', 'loading'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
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

async function chooseAndSave(wrapper: ReturnType<typeof mount>, value: string) {
  await wrapper.find(q('org-visibility-select')).setValue(value)
  await flushPromises()
  await wrapper.find(q('org-visibility-save')).trigger('click')
  await flushPromises()
}

function deferred<T>() {
  let resolveFn!: (v: T) => void
  const promise = new Promise<T>((r) => { resolveFn = r })
  return { promise, resolve: resolveFn }
}

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), { statusCode: status, status, data: code ? { error: { code } } : undefined })
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.updateOrganization.mockResolvedValue({ data: orgOf({ visibility: 'PRIVATE', version: 5 }) })
})

describe('AC-1127-25 / 33: 表示条件と版', () => {
  it('canManageScope のときだけ公開範囲の Select・保存・スイッチを出す', async () => {
    const { wrapper } = mountTab()
    await flushPromises()
    expect(wrapper.find(q('org-visibility-select')).exists()).toBe(true)
    expect(wrapper.find(q('org-visibility-save')).exists()).toBe(true)
    expect(wrapper.find(q('org-supporter-enabled-toggle')).exists()).toBe(true)
  })

  it('canManageScope が false（MEMBER・SUPPORTER・GUEST・他組織の ADMIN・SYSTEM_ADMIN 単独・権限取得失敗）なら編集欄もスイッチも出さない', async () => {
    const { wrapper } = mountTab({ canManageScope: false, isAdmin: true })
    await flushPromises()
    expect(wrapper.find(q('org-visibility-select')).exists()).toBe(false)
    expect(wrapper.find(q('org-visibility-save')).exists()).toBe(false)
    expect(wrapper.find(q('org-supporter-enabled-toggle')).exists()).toBe(false)
  })

  it('現在値と同じなら保存できない', async () => {
    const { wrapper } = mountTab()
    await flushPromises()
    expect(wrapper.find(q('org-visibility-save')).attributes('disabled')).toBeDefined()
  })

  it('version が無ければ PATCH を送らずにエラーを出す', async () => {
    const { wrapper } = mountTab({ org: orgOf({ version: null }) })
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    const confirm = wrapper.find(q('org-visibility-confirm'))
    if (confirm.exists()) {
      await confirm.trigger('click')
      await flushPromises()
    }
    expect(mocks.updateOrganization).not.toHaveBeenCalled()
    expect(mocks.error.mock.calls.length + mocks.handleApiError.mock.calls.length).toBeGreaterThan(0)
  })

  it('version 0 は正しい版として送る', async () => {
    const { wrapper } = mountTab({ org: orgOf({ version: 0 }) })
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenCalledWith('org-a', { visibility: 'PRIVATE', version: 0 })
  })
})

describe('AC-1127-26: 確認ダイアログと保存後の取り直し', () => {
  it('PUBLIC→PRIVATE は向きごとの文言で確認し、やめると PATCH を送らず選択を戻す', async () => {
    const { wrapper } = mountTab()
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    const dialog = wrapper.find(q('org-visibility-confirm-dialog'))
    expect(dialog.exists()).toBe(true)
    expect(dialog.text()).toContain(tr('scope_settings.visibility.confirmToPrivate.body'))
    await wrapper.find(q('org-visibility-cancel')).trigger('click')
    await flushPromises()
    expect(mocks.updateOrganization).not.toHaveBeenCalled()
    expect((wrapper.find(q('org-visibility-select')).element as HTMLSelectElement).value).toBe('PUBLIC')
  })

  it('PRIVATE→PUBLIC も確認し、文言は逆向き', async () => {
    const { wrapper } = mountTab({ org: orgOf({ visibility: 'PRIVATE' }) })
    await flushPromises()
    await chooseAndSave(wrapper, 'PUBLIC')
    expect(wrapper.find(q('org-visibility-confirm-dialog')).text()).toContain(tr('scope_settings.visibility.confirmToPublic.body'))
  })

  it('了承すると {visibility, version} を 1 回だけ送り（連打しても 1 回）、200 ならシェルの詳細を取り直してトーストを出す', async () => {
    const d = deferred<{ data: unknown }>()
    mocks.updateOrganization.mockReturnValueOnce(d.promise)
    const { wrapper, reloadDetail } = mountTab()
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    const confirm = wrapper.find(q('org-visibility-confirm'))
    await confirm.trigger('click')
    await confirm.trigger('click')
    d.resolve({ data: orgOf({ visibility: 'PRIVATE', version: 5 }) })
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenCalledTimes(1)
    expect(mocks.updateOrganization).toHaveBeenCalledWith('org-a', { visibility: 'PRIVATE', version: 4 })
    expect(reloadDetail).toHaveBeenCalledTimes(1)
    expect(mocks.success).toHaveBeenCalledWith(tr('scope_settings.visibility.saved'))
    expect(wrapper.emitted('updated')).toBeUndefined()
  })
})

describe('AC-1127-27: 失敗と取り直しの契約', () => {
  it('409 は競合のトーストを出して reloadDetail で取り直す。表示は保存前の値のまま', async () => {
    mocks.updateOrganization.mockRejectedValueOnce(apiError(409, 'COMMON_003'))
    const { wrapper, reloadDetail } = mountTab()
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.error.mock.calls.flat().concat(mocks.warn.mock.calls.flat())).toContain(tr('scope_settings.conflictReload'))
    expect(reloadDetail).toHaveBeenCalledTimes(1)
    expect((wrapper.find(q('org-visibility-select')).element as HTMLSelectElement).value).toBe('PUBLIC')
  })

  it('その他の失敗は handleApiError に渡し、取り直さない', async () => {
    mocks.updateOrganization.mockRejectedValueOnce(apiError(500))
    const { wrapper, reloadDetail } = mountTab()
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.handleApiError).toHaveBeenCalled()
    expect(reloadDetail).not.toHaveBeenCalled()
  })

  it('保存 200 の後の取り直しが failed（例外を投げない失敗）なら、文言を出して公開範囲の欄とスイッチを操作できなくし、再試行で ok になれば戻す', async () => {
    const reloadDetail = vi.fn<() => Promise<ReloadResult>>().mockResolvedValueOnce('failed').mockResolvedValueOnce('ok')
    const { wrapper } = mountTab({ reloadDetail })
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('org-detail-reload-failed')).text()).toContain(tr('scope_settings.savedButReloadFailed'))
    expect(wrapper.find(q('org-visibility-select')).attributes('disabled')).toBeDefined()
    expect(wrapper.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()

    await wrapper.find(q('org-detail-reload-retry')).trigger('click')
    await flushPromises()
    expect(reloadDetail).toHaveBeenCalledTimes(2)
    expect(wrapper.find(q('org-detail-reload-failed')).exists()).toBe(false)
    expect(wrapper.find(q('org-visibility-select')).attributes('disabled')).toBeUndefined()
    expect(wrapper.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
  })

  it('409 の後の取り直しが failed なら「最新の状態を取得できませんでした」を出して操作できなくする', async () => {
    mocks.updateOrganization.mockRejectedValueOnce(apiError(409, 'COMMON_003'))
    const reloadDetail = vi.fn<() => Promise<ReloadResult>>().mockResolvedValue('failed')
    const { wrapper } = mountTab({ reloadDetail })
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('org-detail-reload-failed')).text()).toContain(tr('scope_settings.reloadFailedAfterConflict'))
    expect(wrapper.find(q('org-visibility-save')).attributes('disabled')).toBeDefined()
  })

  it('殿の補正 中-2: 保存後の取り直しが stale でも、最新要求の ok を確認するまで編集禁止を保ち、再試行の ok で解除する', async () => {
    const reloadDetail = vi.fn<() => Promise<ReloadResult>>().mockResolvedValueOnce('stale').mockResolvedValueOnce('ok')
    const { wrapper } = mountTab({ reloadDetail })
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('org-visibility-select')).attributes('disabled')).toBeDefined()
    expect(wrapper.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeDefined()
    await wrapper.find(q('org-detail-reload-retry')).trigger('click')
    await flushPromises()
    expect(wrapper.find(q('org-visibility-select')).attributes('disabled')).toBeUndefined()
  })
})

describe('AC-1127-28: supporterEnabled のスイッチ（組織）', () => {
  it('OFF にする前に「今いるサポーターと承認待ちは残ります」と確認し、了承で {supporterEnabled:false, version} を送って取り直す', async () => {
    const { wrapper, reloadDetail } = mountTab()
    await flushPromises()
    await wrapper.find(q('org-supporter-enabled-toggle')).setValue(false)
    await flushPromises()
    expect(mocks.updateOrganization).not.toHaveBeenCalled()
    expect(wrapper.find(q('org-supporter-disable-confirm-dialog')).text()).toContain(tr('scope_settings.supporter.disableConfirm.body'))
    await wrapper.find(q('org-supporter-disable-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenCalledWith('org-a', { supporterEnabled: false, version: 4 })
    expect(reloadDetail).toHaveBeenCalledTimes(1)
  })

  it('ON にするときは確認なしで送る', async () => {
    const { wrapper } = mountTab({ org: orgOf({ supporterEnabled: false }) })
    await flushPromises()
    await wrapper.find(q('org-supporter-enabled-toggle')).setValue(true)
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenCalledWith('org-a', { supporterEnabled: true, version: 4 })
  })

  it('公開範囲を保存して取り直した版（props の更新）で、続けてスイッチを保存する', async () => {
    const reloadDetail = vi.fn<() => Promise<ReloadResult>>().mockResolvedValue('ok')
    const { wrapper } = mountTab({ reloadDetail })
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    await wrapper.setProps({ org: orgOf({ visibility: 'PRIVATE', version: 5 }) })
    await wrapper.find(q('org-supporter-enabled-toggle')).setValue(false)
    await flushPromises()
    await wrapper.find(q('org-supporter-disable-confirm')).trigger('click')
    await flushPromises()
    expect(mocks.updateOrganization).toHaveBeenLastCalledWith('org-a', { supporterEnabled: false, version: 5 })
  })
})

describe('AC-1127-29: ゲート（組織）', () => {
  it('閉鎖・未取得・取得失敗（useExtendedScopeOpen が false）ならスイッチを出さず、表示行は残す', async () => {
    mocks.gateOpen.value = false
    const { wrapper } = mountTab()
    await flushPromises()
    expect(wrapper.find(q('org-supporter-enabled-toggle')).exists()).toBe(false)
    expect(wrapper.find(q('org-supporter-enabled-current')).text()).toBe(tr('scope_settings.supporter.enabled'))
    expect(wrapper.find(q('org-visibility-select')).exists()).toBe(true)
  })

  it.each(['PUBLIC', 'PRIVATE'])('開放中は %s でも設定権限があれば操作できる', async (visibility) => {
    const { wrapper } = mountTab({ org: orgOf({ visibility }) })
    await flushPromises()
    expect(wrapper.find(q('org-supporter-enabled-toggle')).attributes('disabled')).toBeUndefined()
  })
})

describe('AC-1127-34: 権限を失った後', () => {
  it('保存が 403 なら何も変えずにトーストを出し、permissions-stale を emit する', async () => {
    mocks.updateOrganization.mockRejectedValueOnce(apiError(403, 'COMMON_002'))
    const { wrapper, reloadDetail } = mountTab()
    await flushPromises()
    await chooseAndSave(wrapper, 'PRIVATE')
    await wrapper.find(q('org-visibility-confirm')).trigger('click')
    await flushPromises()
    expect(wrapper.emitted('permissions-stale')).toHaveLength(1)
    expect(mocks.error.mock.calls.flat()).toContain(tr('scope_settings.permissionLost'))
    expect(reloadDetail).not.toHaveBeenCalled()
  })
})

describe('AC-1127-35: 直書きをキーに置き換える', () => {
  it.each([0, 1, 5])('en 表示で人数 %i に日本語が残らない', async (count) => {
    const { wrapper } = mountTab({ org: orgOf({ memberCount: count }) })
    await flushPromises()
    const text = wrapper.find(q('org-member-count')).text()
    expect(text).toContain(String(count))
    expect(text).not.toMatch(/人/)
  })

  it('en 表示で「公開設定」「サポーター機能」「有効／無効」が残らない', async () => {
    const { wrapper } = mountTab()
    await flushPromises()
    expect(wrapper.text()).not.toMatch(/公開設定|サポーター機能|有効|無効/)
  })
})
