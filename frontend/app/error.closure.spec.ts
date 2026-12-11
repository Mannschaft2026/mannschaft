import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'
import type { Component } from 'vue'
import { createMemoryHistory, createRouter, isNavigationFailure, NavigationFailureType } from 'vue-router'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'

/**
 * 先行リリース A4-1 T4（CMP-261201-2347）: error.vue の閉鎖表示（試練・red 先行）。
 *
 * AC-15 閉鎖（data.reason === 'FEATURE_DISABLED'）は 6 言語の閉鎖文言（loadErrorState.states.featureDisabled）で描き、
 *       reason 以外の data・message・stack は描画しない。ホームへ戻るボタンを出す。
 * AC-9  閉鎖表示は他テナント slug・存在しない slug でも同一（URL・data の違いを画面に出さない）。
 *
 * 以下の前置きは error.spec.ts（CMP-261007-2053）と同じ作り。
 *
 * 前提とする実装:
 * - app/error.vue（Nuxt の error page）。props.error を受け取る。
 *   ログイン画面風の中央カード（auth レイアウト相当）。認証ストアに依存しない。
 * - data-testid: error-page（ルート）/ error-page-title / error-page-description / error-page-home
 * - 文言は common.json の error_page.{not_found_title, not_found_description,
 *   generic_title, generic_description, back_home}
 * - 「ホームへ戻る」は clearError({ redirect: '/' })
 * - statusCode 以外の内部情報（message / statusMessage / stack / data）は描画しない
 *
 * 実装前のため error.vue は it 内で dynamic import する。
 * 言語メッセージの初回読み込みは dev ビルドで数十秒かかるため timeout を長く取る。
 */

const LONG = 300_000
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const

const { clearErrorMock, showErrorMock, authStoreAccess } = vi.hoisted(() => ({
  clearErrorMock: vi.fn(),
  showErrorMock: vi.fn(),
  authStoreAccess: vi.fn(),
}))

mockNuxtImport('clearError', () => clearErrorMock)
mockNuxtImport('showError', () => showErrorMock)
// AC-9: 認証ストア未初期化でも描画が落ちないこと。error.vue が認証ストアに触れたら即座に例外にする。
mockNuxtImport('useAuthStore', () => () => {
  authStoreAccess()
  throw new Error('auth store is not initialized')
})

const here = dirname(fileURLToPath(import.meta.url))

function commonJson(lang: string): Record<string, unknown> {
  return JSON.parse(readFileSync(resolve(here, 'locales', lang, 'common.json'), 'utf-8')) as Record<
    string,
    unknown
  >
}

function errorPageMessages(lang: string): Record<string, string> {
  return (commonJson(lang).error_page ?? {}) as Record<string, string>
}

function featureDisabledMessages(lang: string): { title: string; message: string } {
  const states =
    (
      (commonJson(lang).loadErrorState ?? {}) as {
        states?: Record<string, { title: string; message: string }>
      }
    ).states ?? {}
  return states.featureDisabled ?? { title: '', message: '' }
}

const ERROR_PAGE_PATH = '~/error.vue'

async function loadErrorPage(): Promise<Component> {
  const mod: { default?: Component } = await import(/* @vite-ignore */ ERROR_PAGE_PATH)
  if (!mod.default) throw new Error('error.vue の default export がありません')
  return mod.default
}

type NuxtErrorLike = {
  statusCode: number
  statusMessage?: string
  message?: string
  stack?: string
  data?: unknown
  url?: string
}

async function mountError(error: NuxtErrorLike) {
  const ErrorPage = await loadErrorPage()
  return mountSuspended(ErrorPage, { props: { error } })
}

async function setLocale(code: string) {
  const i18n = useNuxtApp().$i18n as unknown as { setLocale: (c: string) => Promise<void> }
  await i18n.setLocale(code)
}

const SECRET = {
  message: 'SQLSTATE[42S02] team_secret_table team_id=98765 not visible for org 4321',
  statusMessage: 'Team 98765 of organization 4321 not found',
  stack: 'Error: boom\n    at TeamService.findById (com/mannschaft/app/team/TeamService.java:123)',
  data: { resourceId: 98765, organizationId: 4321 },
}

describe('A4-1 error.vue の閉鎖表示', () => {
  beforeEach(async () => {
    clearErrorMock.mockReset()
    authStoreAccess.mockReset()
    vi.spyOn(console, 'error').mockImplementation(() => undefined)
    await setLocale('ja')
  }, LONG)

  afterEach(() => {
    vi.restoreAllMocks()
  })

  for (const lang of LANGS) {
    it(
      `AC-15: 閉鎖は ${lang} の閉鎖文言とホームへ戻るボタンで描画される`,
      async () => {
        await setLocale(lang)
        const msg = featureDisabledMessages(lang)
        expect(msg.title, `${lang} の featureDisabled.title`).toBeTruthy()
        expect(msg.message, `${lang} の featureDisabled.message`).toBeTruthy()
        const wrapper = await mountError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })
        expect(wrapper.find('[data-testid="error-page-feature-disabled"]').exists()).toBe(true)
        expect(wrapper.find('[data-testid="error-page-title"]').text()).toBe(msg.title)
        expect(wrapper.find('[data-testid="error-page-description"]').text()).toBe(msg.message)
        expect(wrapper.find('[data-testid="error-page-home"]').text()).toContain(
          errorPageMessages(lang).back_home,
        )
        expect(wrapper.find('[data-testid="error-page-title"]').text()).not.toBe(
          errorPageMessages(lang).not_found_title,
        )
      },
      LONG,
    )
  }

  it(
    'AC-15: reason 以外の data・message・stack・statusMessage は描画しない',
    async () => {
      const wrapper = await mountError({
        statusCode: 404,
        ...SECRET,
        data: {
          reason: 'FEATURE_DISABLED',
          resourceId: 98765,
          organizationId: 4321,
          gateKey: 'FEATURE_SHIFT_ENABLED',
        },
      })
      expect(wrapper.find('[data-testid="error-page-feature-disabled"]').exists()).toBe(true)
      const html = wrapper.html()
      for (const leak of [
        '98765',
        '4321',
        'SQLSTATE',
        'TeamService',
        'team_secret_table',
        'FEATURE_SHIFT_ENABLED',
        'FEATURE_DISABLED',
      ]) {
        expect(html, `内部情報 ${leak} を出さない`).not.toContain(leak)
      }
    },
    LONG,
  )

  it(
    'AC-9: 他テナント slug・存在しない slug の閉鎖表示は同一',
    async () => {
      const mine = await mountError({
        statusCode: 404,
        data: { reason: 'FEATURE_DISABLED' },
        url: '/teams/my-team/shifts',
      })
      const other = await mountError({
        statusCode: 404,
        data: { reason: 'FEATURE_DISABLED' },
        url: '/teams/other-tenant-team/shifts',
      })
      const missing = await mountError({
        statusCode: 404,
        data: { reason: 'FEATURE_DISABLED' },
        url: '/teams/no-such-team-zzz/shifts',
      })
      const text = mine.find('[data-testid="error-page"]').text()
      expect(other.find('[data-testid="error-page"]').text()).toBe(text)
      expect(missing.find('[data-testid="error-page"]').text()).toBe(text)
    },
    LONG,
  )

  it(
    'AC-15: reason が無い・別の値の 404 は従来の「見つかりません」のまま',
    async () => {
      const msg = errorPageMessages('ja')
      for (const data of [
        undefined,
        { reason: 'OTHER' },
        { reason: 'feature_disabled' },
        'FEATURE_DISABLED',
      ]) {
        const wrapper = await mountError({ statusCode: 404, data })
        expect(wrapper.find('[data-testid="error-page-feature-disabled"]').exists()).toBe(false)
        expect(wrapper.find('[data-testid="error-page-title"]').text()).toBe(msg.not_found_title)
      }
    },
    LONG,
  )

  it(
    'AC-15: 閉鎖表示の「ホームへ戻る」は / へ強制遷移（force）してからエラーを消す（T5: URL と画面をそろえる）',
    async () => {
      // SPA 内遷移で閉鎖したとき、ルーターの現在地は遷移元（/ や /dashboard）のまま URL だけが閉鎖ページを指す。
      // clearError({ redirect: '/' }) は遷移元と同じ地点への遷移として何もしないので、force で URL ごと置き換える。
      const wrapper = await mountError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })
      const replace = vi.spyOn(useNuxtApp().$router, 'replace').mockResolvedValue(undefined)
      clearErrorMock.mockClear()
      await wrapper.find('[data-testid="error-page-home"]').trigger('click')
      await flushPromises()
      expect(replace).toHaveBeenCalledWith({ path: '/', force: true })
      expect(clearErrorMock).toHaveBeenCalledTimes(1)
      expect(clearErrorMock).toHaveBeenCalledWith()
      expect(replace.mock.invocationCallOrder[0]!).toBeLessThan(
        clearErrorMock.mock.invocationCallOrder[0]!,
      )
      replace.mockRestore()
    },
    LONG,
  )

  it(
    'AC-15: 閉鎖表示の「ホームへ戻る」で遷移が失敗（NavigationFailure）したらエラーを消さない',
    async () => {
      const wrapper = await mountError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })
      const fixtureRouter = createRouter({
        history: createMemoryHistory(),
        routes: [{ path: '/', component: { render: () => null } }],
      })
      fixtureRouter.beforeEach(() => false)
      const failure = await fixtureRouter.replace('/')
      if (!isNavigationFailure(failure, NavigationFailureType.aborted)) {
        throw new Error('中断された遷移のテストデータを作成できませんでした')
      }
      const replace = vi.spyOn(useNuxtApp().$router, 'replace').mockResolvedValue(failure)
      clearErrorMock.mockClear()
      showErrorMock.mockClear()
      await wrapper.find('[data-testid="error-page-home"]').trigger('click')
      await flushPromises()
      expect(replace).toHaveBeenCalledWith({ path: '/', force: true })
      expect(clearErrorMock).not.toHaveBeenCalled()
      expect(showErrorMock).not.toHaveBeenCalled()
      replace.mockRestore()
    },
    LONG,
  )

  it(
    'AC-15: 閉鎖表示の「ホームへ戻る」の遷移が例外を投げたら、握りつぶさず showError へ渡し、エラーは消さない',
    async () => {
      const wrapper = await mountError({ statusCode: 404, data: { reason: 'FEATURE_DISABLED' } })
      const boom = new Error('navigation crashed')
      const replace = vi.spyOn(useNuxtApp().$router, 'replace').mockRejectedValue(boom)
      clearErrorMock.mockClear()
      showErrorMock.mockClear()
      await wrapper.find('[data-testid="error-page-home"]').trigger('click')
      await flushPromises()
      expect(showErrorMock).toHaveBeenCalledWith(boom)
      expect(clearErrorMock).not.toHaveBeenCalled()
      replace.mockRestore()
    },
    LONG,
  )
})
