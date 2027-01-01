// @vitest-environment nuxt
// 戦役Z-B 実機E2E SA-12 の根治（試練）: 閲覧中に BE が許可を無効と返した（SUPPORT_ACCESS_002 など。useApi が
// expireLocally を呼ぶ）とき、本物のストアと本物のバナーで、バナーが消え、閲覧のみの抑止が外れ、運営画面へ戻る。
// 実機では、終了処理が画面全体の useState（エラー報告ダイアログの状態など）をその場で undefined にしたため、
// 生きている部品の更新が例外で止まり、バナーの v-if と watch が動かなかった。ここでは画面に常駐する
// エラー報告ダイアログを同時に置き、その状態を壊さないことも確かめる。
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, nextTick } from 'vue'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { VueWrapper } from '@vue/test-utils'
import SupportAccessBanner from '~/components/admin/SupportAccessBanner.vue'
import ErrorReportDialog from '~/components/ErrorReportDialog.vue'
import { useSupportAccessStore } from '~/stores/useSupportAccessStore'
import { useErrorReport } from '~/composables/useErrorReport'
import { SUPPORT_ACCESS_READ_ONLY_CLASS } from '~/composables/useSupportAccessReadOnlyGuard'

const Screen = defineComponent({
  name: 'SupportAccessRevokedScreen',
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

beforeEach(() => {
  assign = vi.fn()
  vi.stubGlobal('location', { ...window.location, assign })
})
afterEach(() => {
  const store = useSupportAccessStore()
  store.expireLocally()
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  document.documentElement.classList.remove(SUPPORT_ACCESS_READ_ONLY_CLASS)
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('戦役Z-B SA-12 許可が無効になったら運営の画面でもバナーが消え、運営画面に戻る', () => {
  it('SA-12 expireLocally（002 の経路）でバナーが消え、閲覧のみの抑止が外れ、/system-admin/support-access へ戻る', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    const wrapper = await mountSuspended(Screen, { attachTo: document.body })
    wrappers.push(wrapper)
    await nextTick()
    expect(document.body.querySelector('[data-testid="support-access-banner"]')).not.toBeNull()
    expect(document.documentElement.classList.contains(SUPPORT_ACCESS_READ_ONLY_CLASS)).toBe(true)

    vi.useFakeTimers()
    // useApi が SUPPORT_ACCESS_002（許可ヘッダー付きの要求）を受けたときに呼ぶ処理
    store.expireLocally()
    await nextTick()
    await nextTick()

    expect(store.isActive).toBe(false)
    expect(store.grantId).toBeNull()
    expect(document.body.querySelector('[data-testid="support-access-banner"]')).toBeNull()
    expect(document.documentElement.classList.contains(SUPPORT_ACCESS_READ_ONLY_CLASS)).toBe(false)

    vi.advanceTimersByTime(5000)
    expect(assign).toHaveBeenCalledWith('/system-admin/support-access')
  })

  it('SA-12 閲覧が無効になっても、画面に常駐する部品の useState（エラー報告）をその場で壊さない', async () => {
    const store = useSupportAccessStore()
    store.startSession(SESSION)
    const wrapper = await mountSuspended(Screen, { attachTo: document.body })
    wrappers.push(wrapper)

    store.expireLocally()
    await nextTick()

    const { state } = useErrorReport()
    expect(state.value).toBeDefined()
    expect(state.value.visible).toBe(false)
  })
})
