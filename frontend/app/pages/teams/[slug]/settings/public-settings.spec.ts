// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { computed, defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { createPinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import TeamPage from './public-settings.vue'
import OrganizationPage from '~/pages/organizations/[slug]/settings/public-settings.vue'
import common from '~/locales/en/common.json'
import publicMessages from '~/locales/en/public.json'

const state = vi.hoisted(() => ({
  allowed: true,
  realRole: null as string | null,
  roleName: 'ADMIN',
  permissions: vi.fn(),
  fetchTeamPublicSettings: vi.fn(),
  fetchOrgPublicSettings: vi.fn(),
  fetchPublicTeam: vi.fn(),
  fetchPublicOrganization: vi.fn(),
  updateTeamPublicSettings: vi.fn(),
  updateOrgPublicSettings: vi.fn(),
  handleApiError: vi.fn(),
  extendedOpen: true,
}))
mockNuxtImport('useExtendedScopeOpen', () => () => computed(() => state.extendedOpen))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'private-scope' } }))
// useTeamAccessGate が先にチーム詳細を引くため、200 を返して本文の処理へ進ませる（CMP-261124-0159 PR-F2d）。
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'team-one', numericId: 1 } }) }))
// happy-dom 環境は Nuxt アプリが無いので、useScopeNotFound が使う useState をキー単位の ref で代替する
const nuxtStates = vi.hoisted(() => new Map<string, unknown>())
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!nuxtStates.has(key)) nuxtStates.set(key, ref(init?.()))
  return nuxtStates.get(key)
})
mockNuxtImport('usePublicApi', () => () => state)
// 通常は模造。realRole を入れたテストだけ本物の useRoleAccess（useApi の応答から roleName を解決）を通す。
mockNuxtImport('useApi', () => () => async () => ({ data: { roleName: state.realRole, permissions: [] } }))
mockNuxtImport('useRoleAccess', (original) => {
  return (...args: Parameters<typeof original>) => state.realRole
    ? original(...args)
    : {
        isAdminOrDeputy: ref(state.allowed),
        roleName: ref(state.roleName),
        loadPermissions: state.permissions,
      }
})
mockNuxtImport('useToast', () => () => ({ add: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: state.handleApiError }))

const wrappers: ReturnType<typeof mount>[] = []
async function mountPage(scope: 'team' | 'organization') {
  const page = scope === 'team' ? TeamPage : OrganizationPage
  const wrapper = mount(
    defineComponent({
      setup: () => ({ page }),
      template: '<Suspense><component :is="page" /></Suspense>',
    }),
    {
      global: {
        plugins: [
          createPinia(),
          createI18n({
            legacy: false,
            locale: 'en',
            messages: {
              ja: {},
              en: { ...common, ...publicMessages },
              zh: {},
              ko: {},
              es: {},
              de: {},
            },
          }),
        ],
        stubs: {
          SlugRenameField: true,
          BackButton: true,
          PageLoading: true,
          Button: {
            props: ['label', 'type'],
            emits: ['click'],
            template:
              '<button :type="type || \'button\'" @click="$emit(\'click\')">{{ label }}</button>',
          },
          ToggleSwitch: {
            props: ['modelValue'],
            emits: ['update:modelValue'],
            template:
              '<input type="checkbox" :checked="modelValue" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
          },
        },
      },
    },
  )
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  state.allowed = true
  state.extendedOpen = true
  state.realRole = null
  state.roleName = 'ADMIN'
  vi.clearAllMocks()
  state.permissions.mockReset().mockResolvedValue({ ok: true })
  for (const fetch of [
    state.fetchTeamPublicSettings,
    state.fetchOrgPublicSettings,
    state.fetchPublicTeam,
    state.fetchPublicOrganization,
  ]) {
    fetch
      .mockReset()
      .mockResolvedValue({ numericId: 1217, timelinePostsPublic: true, publicEventsEnabled: true })
  }
})
afterEach(() => {
  for (const wrapper of wrappers.splice(0)) wrapper.unmount()
})

for (const scope of ['team', 'organization'] as const) {
  const read = () =>
    scope === 'team' ? state.fetchTeamPublicSettings : state.fetchOrgPublicSettings
  const write = () =>
    scope === 'team' ? state.updateTeamPublicSettings : state.updateOrgPublicSettings
  describe(`${scope}の管理公開設定`, () => {
    it('非公開スコープでも公開閲覧APIを使わず管理GETの現在値で初期化する', async () => {
      const wrapper = await mountPage(scope)
      expect(read()).toHaveBeenCalledWith('private-scope')
      expect(state.fetchPublicTeam).not.toHaveBeenCalled()
      expect(state.fetchPublicOrganization).not.toHaveBeenCalled()
      expect(
        (wrapper.get('[data-testid="toggle-timeline-posts-public"]').element as HTMLInputElement)
          .checked,
      ).toBe(true)
    })
    it('設定ハブへ戻る導線がある（ハブから入った画面を行き止まりにしない）', async () => {
      const wrapper = await mountPage(scope)
      const prefix = scope === 'team' ? '/teams' : '/organizations'
      expect(wrapper.find('back-button-stub').attributes('to')).toBe(`${prefix}/private-scope/admin/settings`)
    })
    it('旧応答 roleName=SYSTEM_ADMIN 単独は本物の useRoleAccess で管理者扱いにならず、管理GETも設定フォームも使えない（運営はテナント設定に触れない）', async () => {
      state.realRole = 'SYSTEM_ADMIN'
      const wrapper = await mountPage(scope)
      expect(read()).not.toHaveBeenCalled()
      expect(wrapper.find('form').exists()).toBe(false)
    })
    it('数値IDと変更後timeline値・取得済みevent値を必ず送る', async () => {
      const wrapper = await mountPage(scope)
      await wrapper.get('[data-testid="toggle-timeline-posts-public"]').setValue(false)
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(write()).toHaveBeenCalledWith(1217, {
        timelinePostsPublic: false,
        publicEventsEnabled: true,
      })
    })
    it('イベント公開の切替が取得値で初期化され、変更した値を送る', async () => {
      const wrapper = await mountPage(scope)
      const toggle = wrapper.get('[data-testid="toggle-public-events-enabled"]')
      expect((toggle.element as HTMLInputElement).checked).toBe(true)
      expect(wrapper.text()).toContain('Make events public')
      await toggle.setValue(false)
      await wrapper.get('form').trigger('submit')
      await flushPromises()
      expect(write()).toHaveBeenCalledWith(1217, {
        timelinePostsPublic: true,
        publicEventsEnabled: false,
      })
    })
    it('取得失敗では初期falseのフォームを出さず同じ管理GETで再試行する', async () => {
      read().mockRejectedValueOnce({ statusCode: 503 })
      const wrapper = await mountPage(scope)
      expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
      expect(wrapper.find('form').exists()).toBe(false)
      expect(write()).not.toHaveBeenCalled()
      await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
      await flushPromises()
      expect(read()).toHaveBeenCalledTimes(2)
      expect(wrapper.find('form').exists()).toBe(true)
    })
    it('権限取得失敗を設定値なしと偽らず再試行する', async () => {
      state.permissions.mockResolvedValueOnce({ ok: false, error: { statusCode: 503 } })
      const wrapper = await mountPage(scope)
      expect(wrapper.find('[data-testid="load-error-state"]').exists()).toBe(true)
      expect(wrapper.find('form').exists()).toBe(false)
      await wrapper.get('[data-testid="load-error-state-retry"]').trigger('click')
      await flushPromises()
      expect(state.permissions).toHaveBeenCalledTimes(2)
      expect(wrapper.find('form').exists()).toBe(true)
    })
    it('管理権限がない利用者には設定フォームを出さない', async () => {
      state.allowed = false
      const wrapper = await mountPage(scope)
      expect(wrapper.find('form').exists()).toBe(false)
      expect(write()).not.toHaveBeenCalled()
    })
  })
}

describe('先行リリースの閉鎖中のチームの公開設定（CMP-270101-1415）', () => {
  it('範囲外のイベント公開の切替を出さず、取得値を保持して送る', async () => {
    state.extendedOpen = false
    const wrapper = await mountPage('team')
    expect(wrapper.find('[data-testid="toggle-public-events-enabled"]').exists()).toBe(false)
    await wrapper.get('[data-testid="toggle-timeline-posts-public"]').setValue(false)
    await wrapper.get('form').trigger('submit')
    await flushPromises()
    expect(state.updateTeamPublicSettings).toHaveBeenCalledWith(1217, {
      timelinePostsPublic: false,
      publicEventsEnabled: true,
    })
  })
})
