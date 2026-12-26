import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import AppealsPage from '~/pages/admin/appeals.vue'
import FeedbacksPage from '~/pages/admin/feedbacks.vue'
import UsersPage from '~/pages/admin/users.vue'

/**
 * 異議申立て・フィードバック・ユーザーの画面のうち、画面から消せないデータが要り実機の spec で通せない部分の文言を確かめる
 * （CMP-260905-2214）。
 */
const { api, success } = vi.hoisted(() => ({
  api: {
    getAppeals: vi.fn(),
    reviewAppeal: vi.fn(),
    getFeedbacks: vi.fn(),
    respondToFeedback: vi.fn(),
    updateFeedbackStatus: vi.fn(),
    getDashboardUsers: vi.fn(),
    getUserViolations: vi.fn(),
    unflagYabaiUser: vi.fn(),
  },
  success: vi.fn(),
}))
mockNuxtImport('useModerationApi', () => () => api)
mockNuxtImport('useAdminReportApi', () => () => api)
mockNuxtImport('useSystemAdminApi', () => () => api)
mockNuxtImport('useNotification', () => () => ({ success, error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useAdminScopeGuard', () => () => ({ ready: ref(true) }))

const setLocale = (locale: 'ja' | 'en') => useNuxtApp().$i18n.setLocale(locale)
const dialog = () => [...document.querySelectorAll<HTMLElement>('.p-dialog')].at(-1)!
const dialogText = () => dialog().textContent!
async function click(root: ParentNode, label: string) {
  const found = [...root.querySelectorAll('button')].find((b) => b.textContent!.trim() === label)
  expect(found, label).toBeDefined()
  found!.click()
  await flushPromises()
}

describe('管理画面（異議申立て・フィードバック・ユーザー）の表示言語', () => {
  // 初回の切替は言語ファイル一式の読み込みを伴い、混んだ環境ではテスト1件の制限時間を超えるため、先に済ませる
  beforeAll(async () => {
    await setLocale('en')
    await setLocale('ja')
  }, 60_000)

  beforeEach(() => {
    vi.clearAllMocks()
    document.body.innerHTML = ''
    useScopeStore().setTeamScope(1, 'チーム')
  })

  it.each([
    {
      locale: 'ja', statuses: ['未対応', '承認済み', '却下済み'], ref: '通報 #7', handled: '対応済み',
      steps: [['承認', '異議申立てを承認', '承認する', '承認しました'], ['却下', '異議申立てを却下', '却下する', '却下しました']],
      labels: ['申立て内容', '審査コメント（任意）'],
    },
    {
      locale: 'en', statuses: ['Pending', 'Accepted', 'Rejected'], ref: 'Report #7', handled: 'Resolved',
      steps: [['Accept', 'Accept appeal', 'Accept', 'Appeal accepted'], ['Reject', 'Reject appeal', 'Reject', 'Appeal rejected']],
      labels: ['Appeal details', 'Review comment (optional)'],
    },
  ] as const)('$locale: 異議申立ての状態・承認・却下', async ({ locale, statuses, ref: violation, handled, steps, labels }) => {
    await setLocale(locale)
    api.getAppeals.mockResolvedValue({
      data: ['PENDING', 'ACCEPTED', 'REJECTED'].map((status, i) => ({
        id: i + 1, userId: 9, displayName: 'U', reportId: 7, actionId: 3, status, appealReason: 'T', reviewedBy: null,
        reviewNote: null, reviewedAt: null,
        createdAt: '2026-01-01T00:00:00Z',
      })),
      meta: { total: 3, page: 0, size: 20, totalPages: 1 },
    })
    for (const [action, title, submit, notice] of steps) {
      const wrapper = await mountSuspended(AppealsPage, { attachTo: document.body })
      await flushPromises()
      const rows = wrapper.findAll('tbody tr')
      expect(rows.map((r) => r.find('.p-tag').text())).toEqual(statuses)
      expect(rows[0]!.text()).toContain(violation)
      expect(rows[1]!.text()).toContain(handled)
      await click(rows[0]!.element, action)
      expect(dialogText()).toContain(title)
      for (const label of labels) expect(dialogText()).toContain(label)
      await click(dialog(), submit)
      expect(success).toHaveBeenLastCalledWith(notice)
      wrapper.unmount()
    }
    expect(api.reviewAppeal.mock.calls.map(([, body]) => body.status)).toEqual(['ACCEPTED', 'REJECTED'])
  })

  it.each([
    {
      locale: 'ja', respond: ['回答', 'フィードバック回答', '公開回答にする', '回答する', '回答しました'], response: '回答',
      change: ['ステータス', 'ステータス変更', '新しいステータス', '変更する', 'ステータスを変更しました'], current: '対応中',
    },
    {
      locale: 'en', respond: ['Respond', 'Respond to feedback', 'Make this response public', 'Send response', 'Response sent'], response: 'Response',
      change: ['Status', 'Change status', 'New status', 'Change', 'Status changed'], current: 'In progress',
    },
  ] as const)('$locale: フィードバックの回答とステータス変更', async ({ locale, respond, response, change, current }) => {
    await setLocale(locale)
    api.getFeedbacks.mockResolvedValue({
      data: [{
        id: 5, category: 'BUG', title: 'T', body: 'B', status: 'IN_PROGRESS', voteCount: 0, isAnonymous: false,
        adminResponse: null, isPublicResponse: false, createdAt: '2026-01-01T00:00:00',
      }],
      meta: { total: 1, page: 0, size: 20, totalPages: 1 },
    })
    const wrapper = await mountSuspended(FeedbacksPage, { attachTo: document.body })
    await flushPromises()
    for (const [action, title, label, submit, notice] of [respond, change]) {
      await click(wrapper.find('tbody').element, action)
      expect(dialogText()).toContain(title)
      expect(dialogText()).toContain(label)
      if (action === change[0]) expect(dialogText()).toContain(current)
      else expect([...dialog().querySelectorAll('label')].map((e) => e.textContent!.trim())).toContain(response)
      await click(dialog(), submit)
      expect(success).toHaveBeenLastCalledWith(notice)
    }
    expect(api.respondToFeedback).toHaveBeenCalledWith(5, { adminResponse: '', isPublicResponse: false })
    expect(api.updateFeedbackStatus).toHaveBeenCalledWith(5, { status: 'IN_PROGRESS' })
    wrapper.unmount()
  })

  it.each([
    {
      locale: 'ja', open: '違反履歴', unflag: '解除', notice: 'やばいフラグを解除しました',
      labels: ['有効警告数', 'コンテンツ削除数', '違反合計', 'やばいフラグ', '違反一覧', '種別', '理由', '日時'], tags: ['有効', '無効'],
    },
    {
      locale: 'en', open: 'Violation history', unflag: 'Remove', notice: 'High-risk flag removed',
      labels: ['Active warnings', 'Deleted content', 'Total violations', 'High-risk flag', 'Violations', 'Type', 'Reason', 'Date and time'],
      tags: ['Active', 'Inactive'],
    },
  ] as const)('$locale: ユーザーの違反履歴とフラグ解除', async ({ locale, open, unflag, notice, labels, tags }) => {
    await setLocale(locale)
    api.getDashboardUsers.mockResolvedValue({ data: [{ id: 3, displayName: 'U', email: 'u@example.com' }], meta: { total: 1 } })
    api.getUserViolations.mockResolvedValue({
      data: {
        userId: 3, activeWarningCount: 1, activeContentDeleteCount: 1, totalViolationCount: 2, yabai: true,
        violations: [true, false].map((isActive, i) => ({
          id: i, violationType: 'WARNING', reason: 'SPAM', isActive, createdAt: '2026-01-01T00:00:00',
        })),
      },
    })
    const wrapper = await mountSuspended(UsersPage, { attachTo: document.body })
    await flushPromises()
    await click(wrapper.find('tbody').element, open)
    for (const label of labels) expect(dialogText()).toContain(label)
    expect([...dialog().querySelectorAll('tbody .p-tag')].map((e) => e.textContent!.trim())).toEqual(tags)
    await click(dialog(), unflag)
    expect(api.unflagYabaiUser).toHaveBeenCalledWith(3)
    expect(success).toHaveBeenLastCalledWith(notice)
    wrapper.unmount()
  })
})
