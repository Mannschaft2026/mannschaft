// @vitest-environment nuxt
/**
 * CMP-270101-0902: 画面を再読み込みせずに利用者が替わったとき、ベルの件数（badge:notifCount）に
 * 前の利用者の数を出さない。認証ストアとベルは実物を使い、API の応答だけを差し替える。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import NotificationBell from '~/components/notification/NotificationBell.vue'

const mocks = vi.hoisted(() => ({ getUnreadCount: vi.fn(), getChannels: vi.fn(), api: vi.fn() }))
mockNuxtImport('navigateTo', () => vi.fn())
mockNuxtImport('useNotificationApi', () => () => ({ getUnreadCount: mocks.getUnreadCount }))
mockNuxtImport('useChatApi', () => () => ({ getChannels: mocks.getChannels }))
mockNuxtImport('useApi', () => () => mocks.api)

type CountResponse = { data: { unreadCount: number } }
const response = (unreadCount: number): CountResponse => ({ data: { unreadCount } })
function deferCount() {
  let resolve!: (value: CountResponse) => void
  mocks.getUnreadCount.mockReturnValueOnce(new Promise<CountResponse>((r) => { resolve = r }))
  return resolve
}
const badge = () => useState<number>('badge:notifCount', () => 0)
function signIn(id: number) {
  const authStore = useAuthStore()
  authStore.user = { id, email: '', fullName: `利用者${id}`, profileImageUrl: null }
}
let wrapper: Awaited<ReturnType<typeof mountBell>> | null = null
const mountBell = () => mountSuspended(NotificationBell, { global: { stubs: { Popover: true } } })
const shown = () => wrapper!.findAll('.p-badge').map((el) => el.text())

describe('CMP-270101-0902: ログアウトとベルの件数', () => {
  beforeEach(() => {
    mocks.getUnreadCount.mockReset().mockResolvedValue(response(7))
    mocks.getChannels.mockReset().mockResolvedValue({ data: [] })
    mocks.api.mockReset().mockResolvedValue({ data: [] })
    badge().value = 0
    signIn(1)
  })
  afterEach(() => {
    wrapper?.unmount()
    wrapper = null
  })

  it('非同期の後始末を待たずに 0 になり、次の利用者の件数が届くまで前の件数を出さない', async () => {
    wrapper = await mountBell()
    await flushPromises()
    expect(shown()).toEqual(['7'])

    const done = useAuthStore().logout()
    expect(badge().value).toBe(0)
    await done
    wrapper.unmount()

    signIn(2)
    const resolveNext = deferCount()
    wrapper = await mountBell()
    await flushPromises()
    expect(shown()).toEqual([])
    resolveNext(response(2))
    await flushPromises()
    expect(shown()).toEqual(['2'])
  })

  it('ログアウト前にベルが出した要求の応答が後から届いても書き戻さない', async () => {
    const resolveOld = deferCount()
    wrapper = await mountBell()
    await useAuthStore().logout()
    resolveOld(response(7))
    await flushPromises()
    expect(badge().value).toBe(0)
  })

  it('前の利用者の応答が、次の利用者の件数のあとに届いても上書きしない', async () => {
    const resolveOld = deferCount()
    wrapper = await mountBell()
    await useAuthStore().logout()
    wrapper.unmount()
    signIn(2)
    mocks.getUnreadCount.mockResolvedValueOnce(response(2))
    wrapper = await mountBell()
    await flushPromises()
    resolveOld(response(7))
    await flushPromises()
    expect(shown()).toEqual(['2'])
  })

  it('操作のあとの取り直し（useBellBadge）の応答がログアウト後に届いても書き戻さない', async () => {
    const { captureSession, syncBellBadge } = useBellBadge()
    const resolveOld = deferCount()
    const pending = syncBellBadge(captureSession())
    await useAuthStore().logout()
    resolveOld(response(7))
    await pending
    expect(badge().value).toBe(0)
  })
})
