// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, type EffectScope } from 'vue'
import type { AnnouncementPreviewResponse, AnnouncementPreviewTarget } from './useAnnouncementPreview'
import { isAnnouncementSourceUrl, toLockedPaywall, useAnnouncementPreview } from './useAnnouncementPreview'

const { api, capture, warn, notificationError } = vi.hoisted(() => ({
  api: vi.fn(), capture: vi.fn(), warn: vi.fn(), notificationError: vi.fn(),
}))
vi.mock('~/composables/useApi', () => ({ useApi: () => api }))
vi.mock('~/composables/useErrorReport', () => ({ useErrorReport: () => ({ captureQuiet: capture }) }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ warn, error: notificationError }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))

const target: AnnouncementPreviewTarget = { id: 12, scopeType: 'ORGANIZATION', scopeId: 7, title: '連絡', isRead: false }
function full(id = 12, body: string | undefined = '本文'): AnnouncementPreviewResponse {
  return {
    feedId: id, scopeType: 'ORGANIZATION', scopeId: 7, accessState: 'FULL',
    sourceType: 'BLOG_POST', sourceId: 31, sourceUrl: '/blog/posts/notice?organizationId=7',
    blogPost: { id: 31, content: { body } }, bulletinThread: null, attachments: [], paywall: null,
  }
}
function locked(): AnnouncementPreviewResponse {
  return { feedId: 12, scopeType: 'ORGANIZATION', scopeId: 7, accessState: 'LOCKED', sourceType: null, sourceId: null, sourceUrl: null, blogPost: null, bulletinThread: null, attachments: [], paywall: null }
}
function lockedWithPaywall(items: NonNullable<AnnouncementPreviewResponse['paywall']>['requiredItems']): AnnouncementPreviewResponse {
  return { ...locked(), paywall: { accessible: false, titleHidden: false, requiredItems: items } }
}
function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
let scope: EffectScope
function create() {
  const onRead = vi.fn()
  const onUnavailable = vi.fn()
  scope = effectScope()
  const value = scope.run(() => useAnnouncementPreview({ onRead, onUnavailable }))!
  return { ...value, onRead, onUnavailable }
}
beforeEach(() => { vi.resetAllMocks() })
afterEach(() => { scope?.stop() })

describe('お知らせ本文プレビュー', () => {
  it('PREVIEW-02/11/17: 開くまで取得せず、項目の実scopeへGETし描画後だけ既読POSTする', async () => {
    const preview = create()
    expect(api).not.toHaveBeenCalled()
    api.mockResolvedValue({ data: full() })
    await preview.open(target)
    expect(api).toHaveBeenCalledTimes(1)
    expect(api.mock.calls[0]?.[0]).toBe('/api/v1/organizations/7/announcements/12/preview')
    expect(preview.state.value).toBe('FULL')
    await preview.markDisplayed()
    expect(api.mock.calls[1]?.[0]).toBe('/api/v1/organizations/7/announcements/12/read')
    expect(preview.onRead).toHaveBeenCalledWith(target)
    await preview.markDisplayed()
    expect(api).toHaveBeenCalledTimes(2)
  })

  it.each(['', undefined])('PREVIEW-03/11: 空・省略本文(%s)はFULL、既読済みでも最新GETをする', async (body) => {
    const preview = create()
    const response = full()
    response.blogPost = { id: 31, content: { body } }
    api.mockResolvedValue({ data: response })
    await preview.open({ ...target, isRead: true })
    await preview.markDisplayed()
    expect(preview.state.value).toBe('FULL')
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('PREVIEW-07/11: LOCKEDは本文を持たず既読にしない', async () => {
    const preview = create()
    api.mockResolvedValue({ data: locked() })
    await preview.open(target)
    await preview.markDisplayed()
    expect(preview.state.value).toBe('LOCKED')
    expect(preview.preview.value).toBeNull()
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('PREVIEW-03/11: null本文でも認可FULLを空本文として保持する', async () => {
    const preview = create()
    api.mockResolvedValue({ data: { ...full(), blogPost: { id: 31, content: { body: null } } } })
    await preview.open({ ...target, isRead: true })
    await preview.markDisplayed()
    expect(preview.state.value).toBe('FULL')
    expect(api).toHaveBeenCalledTimes(1)
  })

  it('PREVIEW-07: LOCKEDに秘密本文を含む契約違反はfail-closed', async () => {
    const preview = create()
    api.mockResolvedValue({ data: { ...locked(), blogPost: { content: { body: '秘密' } } } })
    await preview.open(target)
    expect(preview.state.value).toBe('ERROR')
    expect(preview.preview.value).toBeNull()
  })

  it('PREVIEW-10: Aの遅い応答がBの本文を上書きしない', async () => {
    const preview = create()
    const first = deferred<{ data: AnnouncementPreviewResponse }>()
    api.mockReturnValueOnce(first.promise).mockResolvedValueOnce({ data: full(13, 'B') })
    const pending = preview.open(target)
    const signal = api.mock.calls[0]?.[1].signal as AbortSignal
    await preview.open({ ...target, id: 13 })
    expect(signal.aborted).toBe(true)
    first.resolve({ data: full(12, 'A') })
    await pending
    expect(preview.preview.value?.feedId).toBe(13)
    expect(preview.preview.value?.blogPost?.content?.body).toBe('B')
  })

  it('PREVIEW-10/11: GET完了前closeは遅い応答を破棄しPOSTしない', async () => {
    const preview = create()
    const first = deferred<{ data: AnnouncementPreviewResponse }>()
    api.mockReturnValue(first.promise)
    const pending = preview.open(target)
    preview.close()
    first.resolve({ data: full() })
    await pending
    await preview.markDisplayed()
    expect(preview.state.value).toBe('CLOSED')
    expect(preview.preview.value).toBeNull()
    expect(api).toHaveBeenCalledTimes(1)
  })

  it.each([true, false])('PREVIEW-10: 旧GETの失敗は閉じた後(%s)やB表示に混入しない', async (closed) => {
    const preview = create()
    const first = deferred<{ data: AnnouncementPreviewResponse }>()
    api.mockReturnValueOnce(first.promise).mockResolvedValueOnce({ data: full(13, 'B') })
    const pending = preview.open(target)
    if (closed) preview.close()
    else await preview.open({ ...target, id: 13 })
    first.reject({ statusCode: 404, data: { error: { code: 'ANNOUNCE_001' } } })
    await pending
    expect(preview.state.value).toBe(closed ? 'CLOSED' : 'FULL')
    expect(preview.error.value).toBeNull()
    expect(preview.onUnavailable).not.toHaveBeenCalled()
    expect(capture).not.toHaveBeenCalled()
    if (!closed) expect(preview.preview.value?.feedId).toBe(13)
  })

  it('PREVIEW-11: 表示済みPOST開始後closeは当該feed一覧だけ既読更新する', async () => {
    const preview = create()
    const read = deferred<unknown>()
    api.mockResolvedValueOnce({ data: full() }).mockReturnValueOnce(read.promise)
    await preview.open(target)
    const pending = preview.markDisplayed()
    preview.close()
    read.resolve({ data: {} })
    await pending
    expect(preview.onRead).toHaveBeenCalledWith(target)
    expect(preview.state.value).toBe('CLOSED')
    expect(preview.preview.value).toBeNull()
  })

  it('PREVIEW-09: 取得失敗を空扱いせず手動再試行する', async () => {
    const preview = create()
    api.mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ data: full() })
    await preview.open(target)
    expect(preview.state.value).toBe('ERROR')
    expect(preview.onUnavailable).not.toHaveBeenCalled()
    await preview.retry()
    expect(preview.state.value).toBe('FULL')
  })

  it('PREVIEW-10/11: Aの既読POST完了はBの表示を変更せずA一覧だけへ通知する', async () => {
    const preview = create()
    const read = deferred<unknown>()
    api.mockResolvedValueOnce({ data: full() }).mockReturnValueOnce(read.promise)
      .mockResolvedValueOnce({ data: full(13, 'B') })
    await preview.open(target)
    const pending = preview.markDisplayed()
    await preview.open({ ...target, id: 13 })
    read.resolve({ data: {} })
    await pending
    expect(preview.onRead.mock.calls).toEqual([[target]])
    expect(preview.preview.value?.feedId).toBe(13)
    expect(preview.state.value).toBe('FULL')
  })

  it('PREVIEW-12: read404は表示本文を消去して当該カードを除去する', async () => {
    const preview = create()
    api.mockResolvedValueOnce({ data: full() }).mockRejectedValueOnce({ statusCode: 404, data: { error: { code: 'ANNOUNCE_001' } } })
    await preview.open(target)
    await preview.markDisplayed()
    expect(preview.preview.value).toBeNull()
    expect(preview.state.value).toBe('UNAVAILABLE')
    expect(preview.onUnavailable).toHaveBeenCalledWith(target)
    expect(preview.onRead).not.toHaveBeenCalled()
  })

  it.each(['LOCKED', 'ERROR'] as const)('PREVIEW-11: %sを閉じても既読POSTしない', async (state) => {
    const preview = create()
    if (state === 'LOCKED') api.mockResolvedValueOnce({ data: locked() })
    else api.mockRejectedValueOnce(new Error('offline'))
    await preview.open(target)
    expect(preview.state.value).toBe(state)
    preview.close()
    await preview.markDisplayed()
    expect(api).toHaveBeenCalledTimes(1)
    expect(preview.onRead).not.toHaveBeenCalled()
  })

  it('PREVIEW-09/10: 再試行前の古い応答は新しい結果へ混入しない', async () => {
    const preview = create()
    const old = deferred<{ data: AnnouncementPreviewResponse }>()
    api.mockReturnValueOnce(old.promise).mockResolvedValueOnce({ data: full(12, '最新') })
    const pending = preview.open(target)
    await preview.retry()
    old.resolve({ data: full(12, '古い') })
    await pending
    expect(preview.preview.value?.blogPost?.content?.body).toBe('最新')
    expect(api).toHaveBeenCalledTimes(2)
  })

  it('PREVIEW-05/09: ANNOUNCE_001は項目除去・本文なし利用不可', async () => {
    const preview = create()
    api.mockRejectedValue({ statusCode: 404, data: { error: { code: 'ANNOUNCE_001' } } })
    await preview.open(target)
    expect(preview.state.value).toBe('UNAVAILABLE')
    expect(preview.onUnavailable).toHaveBeenCalledWith(target)
    expect(preview.preview.value).toBeNull()
  })

  it('PREVIEW-12: readの5xxは本文保持・未読、401は本文消去', async () => {
    const preview = create()
    api.mockResolvedValueOnce({ data: full() }).mockRejectedValueOnce({ statusCode: 500 })
    await preview.open(target)
    await preview.markDisplayed()
    expect(preview.state.value).toBe('FULL')
    expect(preview.onRead).not.toHaveBeenCalled()
    api.mockRejectedValueOnce({ statusCode: 401 })
    await preview.markDisplayed()
    expect(preview.state.value).toBe('ERROR')
    expect(preview.preview.value).toBeNull()
  })

  it('PREVIEW-08/15: 元URLは対象に対応した内部pathだけ許可する', () => {
    expect(isAnnouncementSourceUrl('/blog/posts/notice?teamId=8', 'BLOG_POST')).toBe(true)
    expect(isAnnouncementSourceUrl('/organizations/org/bulletin?threadId=8', 'BULLETIN_THREAD')).toBe(true)
    expect(isAnnouncementSourceUrl('/blog/posts/notice?teamId=8', 'BLOG_POST', target)).toBe(false)
    expect(isAnnouncementSourceUrl('/blog/posts/notice?organizationId=8', 'BLOG_POST', target)).toBe(false)
    expect(isAnnouncementSourceUrl('/teams/team/bulletin?threadId=8', 'BULLETIN_THREAD', target)).toBe(false)
    for (const url of ['//evil.test/page', 'https://evil.test', '/blog/posts/notice?teamId=8&organizationId=3', '/teams/team/bulletin?threadId=-1', 'javascript:alert(1)']) {
      expect(isAnnouncementSourceUrl(url, 'BLOG_POST')).toBe(false)
    }
  })

  // ── CMP-261011-0035 ALIC-1 AC-B07（FE）: 委任経路の FULL は sourceUrl=null・attachments=[] ──
  function delegated(type: 'BLOG_POST' | 'BULLETIN_THREAD' = 'BLOG_POST'): AnnouncementPreviewResponse {
    return {
      feedId: 12, scopeType: 'ORGANIZATION', scopeId: 7, accessState: 'FULL', sourceType: type, sourceId: 31, sourceUrl: null,
      blogPost: type === 'BLOG_POST' ? { id: 31, content: { body: '委任本文' } } : null,
      bulletinThread: type === 'BULLETIN_THREAD' ? { id: 31, title: '掲示板', body: '<p>委任本文</p>' } : null,
      attachments: [], paywall: null,
    }
  }

  it.each(['BLOG_POST', 'BULLETIN_THREAD'] as const)('AC-ALIC1-B07: 委任 FULL（%s・sourceUrl=null・添付なし）は本文を表示し既読にできる', async (type) => {
    const preview = create()
    api.mockResolvedValueOnce({ data: delegated(type) }).mockResolvedValueOnce({ data: {} })
    await preview.open(target)
    expect(preview.state.value).toBe('FULL')
    expect(preview.preview.value?.sourceUrl).toBeNull()
    await preview.markDisplayed()
    expect(api.mock.calls[1]?.[0]).toBe('/api/v1/organizations/7/announcements/12/read')
    expect(preview.onRead).toHaveBeenCalledWith(target)
  })

  it('AC-ALIC1-B07: sourceUrl=null で添付を含む FULL は契約違反として fail-closed', async () => {
    const preview = create()
    api.mockResolvedValue({ data: { ...delegated('BULLETIN_THREAD'), attachments: [{ id: 5, originalFilename: 'a.pdf', contentType: 'application/pdf' }] } })
    await preview.open(target)
    expect(preview.state.value).toBe('ERROR')
    expect(preview.preview.value).toBeNull()
  })

  it.each(['https://evil.test/blog', '//evil.test/x', '/blog/posts/x?organizationId=8', 'javascript:alert(1)', ''])(
    'AC-ALIC1-B07（回帰）: null 以外の不正・外部 sourceUrl（%s）は FULL にしない', async (url) => {
      const preview = create()
      api.mockResolvedValue({ data: { ...full(), sourceUrl: url } })
      await preview.open(target)
      expect(preview.state.value).toBe('ERROR')
      expect(preview.preview.value).toBeNull()
    })

  describe('CMP-261205-0005: LOCKED のロック表示（paywall）', () => {
    it('LOCKED の paywall を受け入れ、本文は持たず既読にもしない（payable は true のときだけ true）', async () => {
      const preview = create()
      api.mockResolvedValue({ data: lockedWithPaywall([
        { paymentItemId: 5, name: '月会費', faceAmount: 1000, satisfied: false, payable: true },
        { paymentItemId: 6, name: '記事購読', faceAmount: 300, satisfied: false },
      ]) })
      await preview.open(target)
      await preview.markDisplayed()
      expect(preview.state.value).toBe('LOCKED')
      expect(preview.preview.value).toBeNull()
      expect(preview.paywall.value).toEqual({
        accessible: false, titleHidden: false, requiredItems: [
          { paymentItemId: 5, name: '月会費', faceAmount: 1000, satisfied: false, payable: true },
          { paymentItemId: 6, name: '記事購読', faceAmount: 300, satisfied: false, payable: false },
        ],
      })
      expect(api).toHaveBeenCalledTimes(1)
    })

    it('paywall の無い LOCKED（旧 BE）は paywall=null で従来どおり LOCKED', async () => {
      const preview = create()
      api.mockResolvedValue({ data: locked() })
      await preview.open(target)
      expect(preview.state.value).toBe('LOCKED')
      expect(preview.paywall.value).toBeNull()
    })

    const validItem = { paymentItemId: 5, name: '月会費', faceAmount: 1000, satisfied: false, payable: true }
    it.each([
      ['accessible=true', { accessible: true, titleHidden: false, requiredItems: [] }],
      ['titleHidden=true', { accessible: false, titleHidden: true, requiredItems: [] }],
      ['titleHidden=true（項目付き）', { accessible: false, titleHidden: true, requiredItems: [validItem] }],
      ['requiredItems が無い', { accessible: false, titleHidden: false }],
      ['項目の形が崩れている', { accessible: false, titleHidden: false, requiredItems: [{ paymentItemId: 5, name: '月会費' }] }],
      ['項目が null', { accessible: false, titleHidden: false, requiredItems: [null] }],
      ['name が無い', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, name: undefined }] }],
      ['faceAmount が無い', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, faceAmount: undefined }] }],
      ['faceAmount が数値でない', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, faceAmount: '1000' }] }],
      ['satisfied が無い', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, satisfied: undefined }] }],
      ['paymentItemId が無い', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, paymentItemId: undefined }] }],
      ['paymentItemId=0', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, paymentItemId: 0 }] }],
      ['paymentItemId が負', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, paymentItemId: -1 }] }],
      ['paymentItemId が整数でない', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, paymentItemId: 1.5 }] }],
      ['有効な項目に不正な項目が混ざる', { accessible: false, titleHidden: false, requiredItems: [validItem, { ...validItem, paymentItemId: 0 }] }],
    ])('LOCKED の paywall が %s なら fail-closed（ERROR・表示しない）', async (_label, paywall) => {
      const preview = create()
      api.mockResolvedValue({ data: { ...locked(), paywall } })
      await preview.open(target)
      expect(preview.state.value).toBe('ERROR')
      expect(preview.paywall.value).toBeNull()
      expect(preview.preview.value).toBeNull()
    })

    it('FULL なのに paywall が付いていたら fail-closed（本文を出さない）', async () => {
      const preview = create()
      api.mockResolvedValue({ data: { ...full(), paywall: { accessible: false, titleHidden: false, requiredItems: [] } } })
      await preview.open(target)
      expect(preview.state.value).toBe('ERROR')
      expect(preview.preview.value).toBeNull()
      expect(preview.paywall.value).toBeNull()
    })

    it('閉じると paywall も消える', async () => {
      const preview = create()
      api.mockResolvedValue({ data: lockedWithPaywall([{ paymentItemId: 5, name: '月会費', faceAmount: 1000, satisfied: false, payable: true }]) })
      await preview.open(target)
      preview.close()
      expect(preview.paywall.value).toBeNull()
    })

    it('toLockedPaywall は null/undefined を null にする', () => {
      expect(toLockedPaywall(null)).toBeNull()
      expect(toLockedPaywall(undefined)).toBeNull()
    })

    it.each([
      ['titleHidden=true', { accessible: false, titleHidden: true, requiredItems: [validItem] }],
      ['requiredItems が無い', { accessible: false, titleHidden: false }],
      ['項目の欠落', { accessible: false, titleHidden: false, requiredItems: [{ paymentItemId: 5, name: '月会費', satisfied: false }] }],
      ['paymentItemId<=0', { accessible: false, titleHidden: false, requiredItems: [{ ...validItem, paymentItemId: 0 }] }],
    ])('toLockedPaywall は %s を例外にする（呼び出し側が ERROR に倒す）', (_label, paywall) => {
      expect(() => toLockedPaywall(paywall as unknown as Parameters<typeof toLockedPaywall>[0])).toThrow()
    })
  })
})
