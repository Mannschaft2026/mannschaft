// @vitest-environment nuxt
/**
 * CMP-270101-0902: ログアウトすると、受信箱ストア（実物）に残った前の利用者の件数・一覧が空になる。
 * 画面を再読み込みせずに別の利用者がログインしても見えないこと。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import type { InboxItem } from '~/types/inbox'

const mocks = vi.hoisted(() => ({ navigateTo: vi.fn(), getInbox: vi.fn(), getSummary: vi.fn() }))
mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useInboxApi', () => () => ({ getInbox: mocks.getInbox, getSummary: mocks.getSummary }))

const list = { data: { items: [{ id: 'NOTIFICATION:1' } as InboxItem], page: 0, size: 20, totalEstimated: 1, hasMore: true, truncated: false } }
const summary = { data: { byState: { UNREAD: 5, SNOOZED: 2 }, byPriority: {}, bySourceType: {}, truncated: false } }

function expectEmpty() {
  const inbox = useInboxStore()
  expect(inbox.inboxCount).toBe(0)
  expect(inbox.snoozedCount).toBe(0)
  expect(inbox.items).toEqual([])
  expect(inbox.hasMore).toBe(false)
}

describe('CMP-270101-0902: ログアウトと受信箱ストア', () => {
  beforeEach(() => {
    useInboxStore().$reset()
    mocks.getInbox.mockReset().mockResolvedValue(list)
    mocks.getSummary.mockReset().mockResolvedValue(summary)
  })

  it('取得済みの件数・一覧は、非同期の後始末を待たずに空になる', async () => {
    const inbox = useInboxStore()
    await Promise.all([inbox.fetchInbox(), inbox.fetchSummary()])
    expect(inbox.inboxCount).toBe(5)
    expect(inbox.items).toHaveLength(1)

    const done = useAuthStore().logout()
    expectEmpty()
    await done
    expectEmpty()
  })

  it('ログアウト前に出した要求の応答が後から届いても空のまま', async () => {
    let resolveList!: (value: typeof list) => void
    let resolveSummary!: (value: typeof summary) => void
    mocks.getInbox.mockReturnValueOnce(new Promise((resolve) => { resolveList = resolve }))
    mocks.getSummary.mockReturnValueOnce(new Promise((resolve) => { resolveSummary = resolve }))
    const inbox = useInboxStore()
    void inbox.fetchInbox()
    void inbox.fetchSummary()

    await useAuthStore().logout()
    resolveList(list)
    resolveSummary(summary)
    await flushPromises()

    expectEmpty()
  })
})
