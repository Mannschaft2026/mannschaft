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
 * CMP-261010-1128 AC-1128-36（FE 試練）: 受け入れスイッチの注意書き（組織）。
 * 限定公開（PRIVATE）のとき、スイッチの近くに `[data-testid="org-supporter-restricted-entry-notice"]` で
 * `scope_settings.supporter.restrictedEntryNoticeOrg`（「受け入れると、閲覧できない人にも組織名と申請の入口が表示されます。
 * 申請は承認が必要です」）を出す。ON・OFF どちらでも出す。PUBLIC では出さない。
 * 以下はマウントの流儀を CMP-261010-1127 の spec から引き継いだ記述（部品の既存契約）:
 *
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

beforeEach(() => {
  vi.clearAllMocks()
  mocks.gateOpen.value = true
  mocks.updateOrganization.mockResolvedValue({ data: orgOf({ visibility: 'PRIVATE', version: 5 }) })
})

describe('AC-1128-36: 受け入れスイッチの注意書き（組織）', () => {
  it('PRIVATE では ON・OFF とも注意書きを出す', async () => {
    for (const supporterEnabled of [true, false]) {
      const { wrapper } = mountTab({ org: orgOf({ visibility: 'PRIVATE', supporterEnabled }) })
      await flushPromises()
      expect(wrapper.find(q('org-supporter-enabled-toggle')).exists()).toBe(true)
      expect(wrapper.find(q('org-supporter-restricted-entry-notice')).text()).toBe(tr('scope_settings.supporter.restrictedEntryNoticeOrg'))
    }
  })

  it('ja でもその言語の文言で出し、PUBLIC では出さない', async () => {
    const { wrapper: jaWrapper } = mountTab({ org: orgOf({ visibility: 'PRIVATE' }) }, 'ja')
    await flushPromises()
    const jaText = (JSON.parse(readFileSync(resolve('app/locales/ja/common.json'), 'utf-8')) as { scope_settings?: { supporter?: { restrictedEntryNoticeOrg?: string } } }).scope_settings?.supporter?.restrictedEntryNoticeOrg
    expect(typeof jaText).toBe('string')
    expect(jaWrapper.find(q('org-supporter-restricted-entry-notice')).text()).toBe(jaText)

    const { wrapper } = mountTab({ org: orgOf({ visibility: 'PUBLIC' }) })
    await flushPromises()
    expect(wrapper.find(q('org-supporter-restricted-entry-notice')).exists()).toBe(false)
  })
})
