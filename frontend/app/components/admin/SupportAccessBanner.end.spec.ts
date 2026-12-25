// @vitest-environment nuxt
// F10.9 アリシゼーション ALIC-1: 運営がバナーの「閲覧を終了」を押すと、sessions/end 204 の直後に
// 「Cannot read properties of undefined (reading 'visible')」が2件出ていた。終了処理が画面全体の useState を
// その場で undefined にし、画面に常駐するエラー報告ダイアログの watch とエラーハンドラ（capture）が undefined を読んだ。
// 本物のストア・本物のバナー・本物のエラー報告ダイアログを並べ、終了で例外が出ないこと、
// そして本人のデータを残さないため全読み込みで運営画面へ戻ることを確かめる。
//
// ALIC-2: 閲覧中のバナー（画面最上部に固定）が上部ヘッダーを覆い隠していた。バナーは自分の高さを
// --app-top-inset として html に入れ、AppShell がヘッダーと本体をその分だけ下げる。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import SupportAccessBanner from '~/components/admin/SupportAccessBanner.vue'
import ErrorReportDialog from '~/components/ErrorReportDialog.vue'
import { useSupportAccessStore } from '~/stores/useSupportAccessStore'
import { useErrorReport } from '~/composables/useErrorReport'
import { SUPPORT_ACCESS_READ_ONLY_CLASS } from '~/composables/useSupportAccessReadOnlyGuard'

const external = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)

const Screen = defineComponent({
  name: 'SupportAccessEndScreen',
  setup: () => () => h('div', [h(ErrorReportDialog), h(SupportAccessBanner)]),
})

const SESSION = {
  grantId: '0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b',
  targetUserId: 42,
  targetDisplayName: '代理 花子',
  expiresAt: new Date(Date.now() + 24 * 60 * 60 * 1000).toISOString(),
  remainingSeconds: 24 * 60 * 60,
}

const wrappers: VueWrapper[] = []
let assign: ReturnType<typeof vi.fn>
let errors: unknown[]

beforeEach(() => {
  assign = vi.fn()
  errors = []
  vi.stubGlobal('location', { ...window.location, assign })
  external.api.mockReset()
  external.api.mockResolvedValue(undefined)
})
afterEach(() => {
  useSupportAccessStore().expireLocally()
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  document.documentElement.classList.remove(SUPPORT_ACCESS_READ_ONLY_CLASS)
  document.documentElement.style.removeProperty('--app-top-inset')
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

async function mountScreen() {
  const wrapper = await mountSuspended(Screen, {
    attachTo: document.body,
    global: { config: { errorHandler: (err: unknown) => { errors.push(err) } } },
  })
  wrappers.push(wrapper)
  await nextTick()
  return wrapper
}

function endButton(): HTMLButtonElement {
  const button = document.body.querySelector<HTMLButtonElement>('[data-testid="support-access-banner-end"]')
  expect(button, '終了ボタンが無い').not.toBeNull()
  return button!
}

describe('ALIC-1 閲覧を終了しても、画面に常駐する部品が例外を出さない', () => {
  it('ALIC-1 終了ボタンで BE の終了を呼び、エラー報告ダイアログの状態を壊さず、全読み込みで運営画面へ戻る', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    await mountScreen()
    // 画面に常駐するダイアログが持っているのと同じ useState の参照
    const { state } = useErrorReport()

    endButton().click()
    await flushPromises()
    await nextTick()

    expect(external.api).toHaveBeenCalledWith(
      `/api/v1/system-admin/support-access/grants/${SESSION.grantId}/sessions/end`,
      expect.objectContaining({ method: 'POST' }),
    )
    expect(store.isActive).toBe(false)
    expect(state.value).toBeDefined()
    expect(state.value.visible).toBe(false)
    expect(errors).toEqual([])
    // 本人のデータ（useState・Pinia）を運営画面に残さないため、その場で全読み込みする
    expect(assign).toHaveBeenCalledWith('/system-admin/support-access')
  })

  it('ALIC-1 終了の直後にエラーが起きても、エラー報告（capture）が例外を出さずに受け取れる', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    await mountScreen()
    const { state, capture } = useErrorReport()

    endButton().click()
    await flushPromises()

    vi.spyOn(console, 'error').mockImplementation(() => undefined)
    expect(() => capture(new Error('after end'))).not.toThrow()
    await nextTick()
    expect(errors).toEqual([])
    expect(state.value).toBeDefined()
  })

  it('ALIC-1 自分で終了したときは「期限切れ・取消」の知らせを出さない（終了の流れと取り違えない）', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    await mountScreen()
    vi.useFakeTimers()
    endButton().click()
    await vi.advanceTimersByTimeAsync(5000)
    expect(store.ending).toBe(true)
    expect(assign).toHaveBeenCalledTimes(1)
  })
})

describe('ALIC-2 閲覧中のバナーが上部ヘッダーを覆い隠さない', () => {
  it('ALIC-2 閲覧中はバナーの高さを --app-top-inset として html に入れ、終わったら消す', async () => {
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue(
      { x: 0, y: 0, top: 0, left: 0, right: 1280, bottom: 48, width: 1280, height: 48, toJSON: () => ({}) } as DOMRect,
    )
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    await mountScreen()
    await nextTick()
    expect(document.documentElement.style.getPropertyValue('--app-top-inset')).toBe('48px')

    store.expireLocally()
    await nextTick()
    await nextTick()
    expect(document.documentElement.style.getPropertyValue('--app-top-inset')).toBe('')
  })
})
