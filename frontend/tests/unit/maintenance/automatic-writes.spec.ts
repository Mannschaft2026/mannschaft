import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useChatReadSync } from '~/composables/chat/useChatReadSync'
import { useBulletinThreads } from '~/composables/bulletin/useBulletinThreads'
import { useNotificationApi } from '~/composables/useNotificationApi'
import { useDashboardApi } from '~/composables/useDashboardApi'
import { useSpotlightApi } from '~/composables/useSpotlightApi'
import { useAnnouncementFeed } from '~/composables/useAnnouncementFeed'

/**
 * CMP-261224-2207 第3陣: 画面を開いた・通知を押しただけで走る書き込みは、閲覧のみ・停止中に何も知らせない。
 * 通常時の失敗の扱いは変えない。
 */
const external = vi.hoisted(() => ({ fetch: vi.fn<typeof fetch>(), toastAdd: vi.fn() }))
vi.mock('ofetch', async (importOriginal) => {
  const original = await importOriginal<typeof import('ofetch')>()
  return { ...original, ofetch: original.ofetch.create({}, { fetch: external.fetch }) }
})
vi.mock('~/composables/useApiBaseUrl', () => ({ resolveApiBaseUrl: () => 'http://synthetic.invalid' }))
mockNuxtImport('useNotification', () => () => {
  const push = (severity: string) => (summary: string, detail?: string) => external.toastAdd({ severity, summary, detail })
  return { success: push('success'), info: push('info'), warn: push('warn'), error: push('error') }
})

const refuse = (status: number, code: string) =>
  external.fetch.mockImplementation(async () =>
    new Response(JSON.stringify({ error: { code } }), { status, headers: { 'Content-Type': 'application/json' } }))

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
}, 120_000)
beforeEach(() => {
  setActivePinia(createPinia())
  external.fetch.mockReset()
  external.toastAdd.mockReset()
  const toast = useNuxtApp().$toast as { add: (opts: unknown) => void, remove: (opts: unknown) => void }
  vi.spyOn(toast, 'add').mockImplementation((opts) => external.toastAdd(opts))
  vi.spyOn(toast, 'remove').mockImplementation(() => undefined)
  vi.spyOn(console, 'error').mockImplementation(() => undefined)
})
afterEach(() => {
  vi.restoreAllMocks()
})

const writes: [string, () => Promise<unknown>][] = [
  ['チャットの既読', () => useChatReadSync().markChannelRead(1)],
  ['掲示板の既読', () => useBulletinThreads().markRead(1)],
  ['通知を押したときの既読', () => useNotificationApi().markAsRead(1, { userInitiated: false })],
  ['お知らせ通知を押したときの既読', () => useDashboardApi().markNoticeRead(1)],
  ['お知らせを開いたときの既読', () => useAnnouncementFeed('TEAM', 'team-a').markAsReadBeforeOpen({ id: 1, isRead: false } as never)],
  ['広告の表示計上', () => useSpotlightApi().recordView(1, {} as never)],
]

describe('利用者の保存操作ではない書き込み', () => {
  it.each(writes)('%s は閲覧のみで断られても何も出さない', async (_label, write) => {
    refuse(503, 'ADMIN_010')
    await write().catch(() => 'failed')
    expect(external.fetch).toHaveBeenCalled()
    expect(external.toastAdd).not.toHaveBeenCalled()
  })

  it('利用者が押した「未読に戻す」は、閲覧のみを知らせる', async () => {
    refuse(503, 'ADMIN_010')
    await useNotificationApi().markAsUnread(1).catch(() => 'failed')
    expect(external.toastAdd).toHaveBeenCalledTimes(1)
  })

  it('チャットの既読は、停止が理由でない失敗なら呼び出し元へ返す', async () => {
    refuse(400, 'CHAT_001')
    await expect(useChatReadSync().markChannelRead(1)).rejects.toThrow()
  })
})
