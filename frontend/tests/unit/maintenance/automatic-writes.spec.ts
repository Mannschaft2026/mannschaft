import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { useAnnouncementPreview } from '~/composables/useAnnouncementPreview'
import { useWalletApi } from '~/composables/useWalletApi'
import { usePageViewBeacon } from '~/composables/usePageViewBeacon'
import { useQrTokenApi } from '~/composables/jobs/useQrTokenApi'
import { useMemberCardApi } from '~/composables/useMemberCardApi'
import { useBroadcastAudience } from '~/composables/useBroadcastAudience'
import { useConfirmableNotificationApi } from '~/composables/useConfirmableNotificationApi'
import { useProvisioningInvitationApi } from '~/composables/useProvisioningInvitationApi'
import { useTeamLoyaltyApi } from '~/composables/useTeamLoyaltyApi'
import { useWebAuthnLogin } from '~/composables/useWebAuthnLogin'
import { useOfflineSync } from '~/composables/useOfflineSync'
import { offlineDb } from '~/composables/useOfflineDb'
import { useJobCheckInApi } from '~/composables/jobs/useJobCheckInApi'
import { useOfflineQueue } from '~/composables/useOfflineQueue'
import { useActionMemoStore } from '~/stores/useActionMemoStore'
import QrCheckInDisplay from '~/components/jobs/QrCheckInDisplay.vue'
import BroadcastStep3Content from '~/components/announcement/BroadcastStep3Content.vue'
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
  vi.unstubAllGlobals()
})

const writes: [string, () => Promise<unknown>][] = [
  ['チャットの既読', () => useChatReadSync().markChannelRead(1)],
  ['掲示板の既読', () => useBulletinThreads().markRead(1)],
  ['通知を押したときの既読', () => useNotificationApi().markAsRead(1, { userInitiated: false })],
  ['お知らせ通知を押したときの既読', () => useDashboardApi().markNoticeRead(1)],
  ['お知らせを開いたときの既読', () => useAnnouncementFeed('TEAM', 'team-a').markAsReadBeforeOpen({ id: 1, isRead: false } as never)],
  ['広告の表示計上', () => useSpotlightApi().recordView(1, {} as never)],
  ['ウォレットの利用記録', () => useWalletApi().recordUsed('card-1')],
  ['提示モードの開始', () => useWalletApi().startPresentation('group-1')],
  ['画面閲覧の計測', async () => {
    usePageViewBeacon().sendBeacon({ url: `/spec-${Math.random()}` } as never)
    await flushPromises()
  }],
  ['チェックイン QR の自動発行', () => useQrTokenApi().issueToken(1, 'IN')],
  ['会員 QR の表示', () => useMemberCardApi().ensurePlatform()],
  ['宛先の見込み（配信）', () => useBroadcastAudience('org-a').previewAudience({} as never)],
  ['宛先の見込み（確認通知）', () => useConfirmableNotificationApi().previewRecipients('TEAM', 'team-a', {} as never)],
  ['招待の下見', () => useProvisioningInvitationApi().preview('token')],
  ['ポイント受け取り画面の読み込み', () => useTeamLoyaltyApi().bootstrap('token')],
  ['パスキーの先読み', async () => {
    vi.stubGlobal('PublicKeyCredential', vi.fn())
    Object.defineProperty(window, 'isSecureContext', { configurable: true, value: true })
    Object.defineProperty(navigator, 'credentials', { configurable: true, value: { get: vi.fn() } })
    useWebAuthnLogin().prefetchPasskeyLogin()
    await flushPromises()
  }],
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

/** setup の中で作る必要がある composable 用。 */
async function inSetup<T>(factory: () => T): Promise<T> {
  let value!: T
  await mountSuspended(defineComponent({ setup: () => {
    value = factory()
    return () => h('div')
  } }), { route: false })
  return value
}

describe('お知らせのプレビューの既読', () => {
  const target = { id: 12, scopeType: 'ORGANIZATION', scopeId: 7, title: 't', isRead: false } as never
  async function openFull() {
    external.fetch.mockImplementationOnce(async () => new Response(JSON.stringify({ data: {
      feedId: 12, scopeType: 'ORGANIZATION', scopeId: 7, accessState: 'FULL', paywall: null, sourceUrl: null, attachments: [], sourceType: 'BLOG_POST', sourceId: 31,
      blogPost: { id: 31, content: { body: '' } }, bulletinThread: null,
    } }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
    const preview = await inSetup(() => useAnnouncementPreview())
    await preview.open(target)
    expect(preview.state.value).toBe('FULL')
    return preview
  }

  it('閲覧のみで断られても何も出さない', async () => {
    const preview = await openFull()
    refuse(503, 'ADMIN_010')
    await preview.markDisplayed()
    expect(external.fetch).toHaveBeenCalledTimes(2)
    expect(external.toastAdd).not.toHaveBeenCalled()
    expect(preview.state.value).toBe('FULL')
  })

  it('停止が理由でない失敗は、これまでどおり知らせる', async () => {
    const preview = await openFull()
    refuse(400, 'ANNOUNCEMENT_001')
    await preview.markDisplayed()
    expect(external.toastAdd).toHaveBeenCalled()
  })
})

describe('オフラインで貯めた操作の自動送信', () => {
  async function sync() {
    await offlineDb.offlineQueue.clear()
    await offlineDb.offlineQueue.add({
      clientId: 'c1', method: 'POST', path: '/api/v1/things', body: {}, version: null,
      status: 'PENDING', retryCount: 0, errorMessage: null, createdAt: '2026-12-26T00:00:00', syncedAt: null,
    })
    const { syncAll } = await inSetup(() => useOfflineSync())
    await syncAll()
    return offlineDb.offlineQueue.toArray()
  }

  it('閲覧のみで断られたら何も出さず、貯めた操作を残す', async () => {
    refuse(503, 'ADMIN_010')
    const left = await sync()
    expect(external.fetch).toHaveBeenCalled()
    expect(external.toastAdd).not.toHaveBeenCalled()
    expect(left).toMatchObject([{ status: 'PENDING', retryCount: 0 }])
  })
})

describe('画面を開くだけで走る書き込みの呼び出し側', () => {
  it('チェックイン QR の発行が止められても、独自の知らせを出さない', async () => {
    refuse(503, 'ADMIN_010')
    const wrapper = await mountSuspended(QrCheckInDisplay, { props: { contractId: 1, type: 'IN' }, route: false })
    await flushPromises()
    expect(external.fetch).toHaveBeenCalled()
    expect(external.toastAdd).not.toHaveBeenCalled()
    wrapper.unmount()
  })

  it('告知の宛先の確認が止められても、失敗の文言を出さない', async () => {
    refuse(503, 'ADMIN_010')
    const wrapper = await mountSuspended(BroadcastStep3Content, { route: false, props: {
      scopeType: 'ORGANIZATION', scopeId: 'org-a', broadcasting: false,
      modelValue: {
        step: 3, targetRole: 'MEMBERS_AND_ABOVE', targetMode: 'GROUPS', targetTeamIds: null, targetGroupIds: ['1'],
        targetGroupRange: null, includeUnassigned: false, templateEmptied: false, selectedChannel: 'BULLETIN_THREAD',
        templateId: null, priority: 'NORMAL', expiresAt: null, content: {},
      },
    } })
    await flushPromises()
    expect(external.fetch).toHaveBeenCalled()
    expect(wrapper.text()).not.toContain(useNuxtApp().$i18n.t('announcement.preview_failed'))
  })

  it('チェックインの自動再送が止められても何も出さない', async () => {
    refuse(503, 'ADMIN_010')
    const api = await inSetup(() => useJobCheckInApi())
    await api.enqueueForRetry({ contractId: 1, token: 'qr', type: 'IN', scannedAt: '2026-12-26T00:00:00Z' } as never)
    await api.flushQueue()
    expect(external.fetch).toHaveBeenCalled()
    expect(external.toastAdd).not.toHaveBeenCalled()
  })

  it.each([
    ['作成', undefined],
    ['公開', 900],
  ])('行動メモの自動送信で%sが止められても、エラーを出さず項目を残す', async (_label, createdId) => {
    await useOfflineQueue().clearAll()
    await useOfflineQueue().enqueue({ content: 'a', category: 'WORK' } as never, -1, 7)
    const json = (status: number, body: object) =>
      new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
    // 読み取りは停止中も通る。書き込みは、作成済みの場合の1件目を除いて断る
    let writes = 0
    external.fetch.mockImplementation(async (input, init) => {
      const method = (init?.method ?? (input instanceof Request ? input.method : 'GET')).toUpperCase()
      if (method === 'GET') return json(200, { data: [] })
      if (createdId && ++writes === 1) return json(201, { data: { id: createdId, content: 'a' } })
      return json(503, { error: { code: 'ADMIN_010' } })
    })
    const store = await inSetup(() => useActionMemoStore())
    await store.flushOfflineQueue({ automatic: true })
    expect(external.fetch).toHaveBeenCalled()
    expect(external.toastAdd).not.toHaveBeenCalled()
    expect(store.error).toBeNull()
    expect(await useOfflineQueue().getAll()).toHaveLength(1)
  })
})
