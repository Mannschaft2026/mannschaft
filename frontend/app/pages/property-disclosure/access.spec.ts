import { useAuthStore, useNuxtApp } from '#imports'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import DisclosureEdit from './[id].vue'
import DisclosureExports from './exports.vue'
import DisclosureIndex from './index.vue'

/**
 * CMP-261226-1810: 重要事項説明書の3画面は、管理者・副管理者と確定するまで disclosure の API を1つも呼ばない。
 * 組織の解決（useDisclosureAccess）と権限の判定（useRoleAccess）は本物を使い、API の応答だけを差し替える。
 */
const mocks = vi.hoisted(() => ({
  query: null as unknown as { organizationId?: string | string[] },
  myOrganizations: vi.fn(),
  getPermissions: vi.fn(),
  disclosure: vi.fn(),
  navigateTo: vi.fn(),
  notify: vi.fn(),
}))
mockNuxtImport('useApi', () => () => (url: string, options?: { method?: string }) => {
  const path = url.split('?')[0]!
  if (path === '/api/v1/me/organizations') return mocks.myOrganizations(url)
  if (path.endsWith('/me/permissions')) return mocks.getPermissions(path)
  if (path.includes('/disclosure-')) return mocks.disclosure(path, options?.method ?? 'GET')
  return Promise.reject(new Error(`想定外の API: ${path}`))
})
mockNuxtImport('useRoute', async () => {
  const { reactive } = await import('vue')
  mocks.query = reactive({ organizationId: '7' })
  return () => ({ path: '/x', query: mocks.query, hash: '', params: { id: '42' } })
})
mockNuxtImport('navigateTo', () => mocks.navigateTo)
mockNuxtImport('useNotification', () => () => ({
  success: mocks.notify, error: mocks.notify, warn: mocks.notify, info: mocks.notify,
}))

const access = (roleName: string | null, scopeAdminOrDeputy: boolean) =>
  ({ data: { roleName, permissions: [], scopeAdmin: roleName === 'ADMIN', scopeAdminOrDeputy } })
const organizations = { data: [{ id: 7, slug: 'org-seven' }, { id: 8, slug: 'org-eight' }] }
const draft = (title: string) => ({
  id: 42, title, status: 'DRAFT', version: 1, templateId: 17, templateVersionSnapshot: '1',
  targetDwellingUnitId: null, formData: {}, updatedAt: '2026-05-01T09:00:00',
})
const exported = (code: string) => ({
  exportId: 70, draftId: 42, templateCodeSnapshot: code, templateVersionSnapshot: '1', outputFormat: 'PDF',
  sha256: 'a'.repeat(64), expiresAt: null, createdAt: '2026-05-06T09:00:00',
})
/** 組織ごとに見分けられる中身を返す。 */
function respond(path: string): unknown {
  const mark = path.includes('/organizations/8/') ? '組織8の内容' : '組織7の内容'
  if (path.includes('/disclosure-templates')) return { data: { id: 17, name: '様式', version: '1', formSchema: { sections: [] } } }
  if (path.endsWith('/disclosure-drafts/42')) return { data: draft(mark) }
  if (path.endsWith('/disclosure-drafts')) return { data: [draft(mark)] }
  if (path.endsWith('/disclosure-exports')) return { data: [exported(mark)] }
  throw new Error(`想定外の disclosure API: ${path}`)
}
function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

describe.each([
  ['一覧', DisclosureIndex, '/api/v1/organizations/7/disclosure-drafts', ['disclosure-new-draft-btn', 'disclosure-exports-link']],
  ['編集', DisclosureEdit, '/api/v1/organizations/7/disclosure-drafts/42', ['disclosure-save-btn', 'disclosure-export-button']],
  ['出力履歴', DisclosureExports, '/api/v1/organizations/7/disclosure-exports', ['disclosure-download-70']],
] as const)('CMP-261226-1810 重要事項説明書の画面（%s）', (_label, page, firstPath, actions) => {
  let wrapper: VueWrapper
  const testid = (id: string) => wrapper.find(`[data-testid="${id}"]`)
  /** 画面の文字と、入力欄に入っている値（編集画面の題名は入力欄にだけ出る）。 */
  const shown = () => [wrapper.text(), ...wrapper.findAll('input').map(i => i.element.value)].join('\n')
  async function mountPage() {
    wrapper = await mountSuspended(page)
    await flushPromises()
  }
  function expectNoContent() {
    for (const id of actions) expect(testid(id).exists()).toBe(false)
    expect(shown()).not.toContain('の内容')
  }

  beforeEach(async () => {
    vi.resetAllMocks()
    await useNuxtApp().$i18n.setLocale('ja')
    mocks.query.organizationId = '7'
    mocks.myOrganizations.mockResolvedValue(organizations)
    mocks.disclosure.mockImplementation(async (path: string) => respond(path))
  })
  afterEach(() => wrapper?.unmount())

  it.each([
    ['ADMIN', '7'],
    ['DEPUTY_ADMIN', '7'],
    ['ADMIN', 'org-seven'],
  ])('%s には organizationId=%s で中身と操作を出す', async (role, query) => {
    mocks.query.organizationId = query
    mocks.getPermissions.mockResolvedValue(access(role, true))
    await mountPage()

    expect(mocks.getPermissions).toHaveBeenCalledExactlyOnceWith('/api/v1/organizations/org-seven/me/permissions')
    expect(mocks.disclosure.mock.calls[0]?.[0]).toBe(firstPath)
    expect(shown()).toContain('組織7の内容')
    for (const id of actions) expect(testid(id).exists()).toBe(true)
    expect(testid('disclosure-access-denied').exists()).toBe(false)
  })

  it.each([
    ['MEMBER', access('MEMBER', false)],
    ['SUPPORTER', access('SUPPORTER', false)],
    ['ロールなし', access(null, false)],
  ])('%s には権限が無い旨だけを出し、disclosure の API を1回も呼ばない', async (_role, response) => {
    mocks.getPermissions.mockResolvedValue(response)
    await mountPage()

    expect(testid('disclosure-access-denied').text()).toContain('この画面をご利用いただけません')
    expect(testid('disclosure-access-denied-retry').exists()).toBe(false)
    expect(mocks.disclosure).not.toHaveBeenCalled()
    expect(mocks.notify).not.toHaveBeenCalled()
    expectNoContent()
  })

  it('アーカイブ済みの組織の管理者にも中身を出す', async () => {
    // BE は includeArchived=true のときだけ、アーカイブ済みの組織を所属一覧に含める
    mocks.myOrganizations.mockImplementation(async (url: string) =>
      new URLSearchParams(url.split('?')[1]).get('includeArchived') === 'true' ? organizations : { data: [] })
    mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
    await mountPage()

    expect(testid('disclosure-access-denied').exists()).toBe(false)
    expect(shown()).toContain('組織7の内容')
  })

  it.each(['999', 'other-org'])('所属していない組織（%s）は権限が無い旨にする', async (query) => {
    mocks.query.organizationId = query
    await mountPage()

    expect(testid('disclosure-access-denied').exists()).toBe(true)
    expect(mocks.getPermissions).not.toHaveBeenCalled()
    expect(mocks.disclosure).not.toHaveBeenCalled()
    expectNoContent()
  })

  it.each([403, 404])('権限の取得が %d なら権限が無い旨にする', async (status) => {
    mocks.getPermissions.mockRejectedValue({ status })
    await mountPage()

    expect(testid('disclosure-access-denied').exists()).toBe(true)
    expect(testid('disclosure-access-error').exists()).toBe(false)
    expect(mocks.disclosure).not.toHaveBeenCalled()
  })

  it.each([
    ['所属組織', () => mocks.myOrganizations],
    ['権限', () => mocks.getPermissions],
  ])('%sの取得に失敗したら「権限なし」と区別し、再試行できる', async (_what, target) => {
    mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
    target().mockRejectedValueOnce({ status: 500 })
    await mountPage()

    expect(testid('disclosure-access-error').exists()).toBe(true)
    expect(testid('disclosure-access-denied').exists()).toBe(false)
    expect(mocks.disclosure).not.toHaveBeenCalled()
    expectNoContent()

    await testid('disclosure-access-error-retry').trigger('click')
    await flushPromises()
    expect(testid('disclosure-access-error').exists()).toBe(false)
    expect(shown()).toContain('組織7の内容')
  })

  it('権限が確定するまでは読み込み中のままで、disclosure の API を呼ばない', async () => {
    const pending = deferred<unknown>()
    mocks.getPermissions.mockReturnValue(pending.promise)
    await mountPage()

    expect(testid('disclosure-access-loading').exists()).toBe(true)
    expect(testid('disclosure-access-denied').exists()).toBe(false)
    expect(mocks.disclosure).not.toHaveBeenCalled()
    expectNoContent()

    pending.resolve(access('ADMIN', true))
    await flushPromises()
    expect(testid('disclosure-access-loading').exists()).toBe(false)
    expect(shown()).toContain('組織7の内容')
  })

  it('利用者が替わったら読み込み済みの内容を消し、権限を確かめ直す', async () => {
    mocks.getPermissions.mockResolvedValueOnce(access('ADMIN', true))
    await mountPage()
    expect(shown()).toContain('組織7の内容')
    const calls = mocks.disclosure.mock.calls.length

    const pending = deferred<unknown>()
    mocks.getPermissions.mockReturnValue(pending.promise)
    const auth = useAuthStore()
    const before = auth.user
    try {
      auth.user = { id: 999 } as unknown as typeof auth.user
      await flushPromises()
      expect(testid('disclosure-access-loading').exists()).toBe(true)
      expectNoContent()

      pending.resolve(access('MEMBER', false))
      await flushPromises()
      expect(testid('disclosure-access-denied').exists()).toBe(true)
      expect(mocks.disclosure).toHaveBeenCalledTimes(calls)
      expectNoContent()
    }
    finally {
      auth.user = before
    }
  })

  it('組織が替わったら読み込み済みの内容を消し、新しい組織の内容だけを出す', async () => {
    mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
    await mountPage()
    expect(shown()).toContain('組織7の内容')

    const pending = deferred<unknown>()
    mocks.getPermissions.mockReturnValue(pending.promise)
    mocks.query.organizationId = '8'
    await flushPromises()
    expectNoContent()

    pending.resolve(access('ADMIN', true))
    await flushPromises()
    expect(mocks.getPermissions).toHaveBeenLastCalledWith('/api/v1/organizations/org-eight/me/permissions')
    expect(shown()).toContain('組織8の内容')
    expect(shown()).not.toContain('組織7の内容')
  })

  it.each(['成功', '失敗'])('前の組織あての遅い応答（%s）は、画面にも通知にも出さない', async (outcome) => {
    mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
    const slow = deferred<unknown>()
    mocks.disclosure.mockImplementationOnce(() => slow.promise)
    await mountPage()

    mocks.query.organizationId = '8'
    await flushPromises()
    expect(shown()).toContain('組織8の内容')

    if (outcome === '成功') slow.resolve(respond(firstPath))
    else slow.reject({ status: 500 })
    await flushPromises()
    expect(shown()).toContain('組織8の内容')
    expect(shown()).not.toContain('組織7の内容')
    expect(mocks.notify).not.toHaveBeenCalled()
  })
})

describe('CMP-261226-1810 重要事項説明書の操作の応答待ち中に組織が替わったとき', () => {
  let wrapper: VueWrapper
  const click = async (id: string) => {
    await wrapper.get(`[data-testid="${id}"]`).trigger('click')
    await flushPromises()
  }
  /** 指定したパスとメソッドの応答だけを止める。 */
  function hold(suffix: string, method: string) {
    const slow = deferred<unknown>()
    mocks.disclosure.mockImplementation(async (path: string, m: string) =>
      path.endsWith(`/organizations/7${suffix}`) && m === method ? slow.promise : respond(path))
    return slow
  }

  beforeEach(() => {
    vi.resetAllMocks()
    mocks.query.organizationId = '7'
    mocks.myOrganizations.mockResolvedValue(organizations)
    mocks.getPermissions.mockResolvedValue(access('ADMIN', true))
    vi.spyOn(window, 'open').mockReturnValue(null)
    vi.stubGlobal('confirm', () => true)
  })
  afterEach(() => {
    wrapper?.unmount()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('保存の応答で前の組織の下書きを出さない', async () => {
    const slow = hold('/disclosure-drafts/42', 'PUT')
    wrapper = await mountSuspended(DisclosureEdit)
    await flushPromises()
    await click('disclosure-save-btn')
    mocks.query.organizationId = '8'
    await flushPromises()
    slow.resolve({ data: draft('組織7の内容') })
    await flushPromises()

    const title = wrapper.get<HTMLInputElement>('[data-testid="disclosure-edit-title"]').element
    expect(title.value).toBe('組織8の内容')
    expect(mocks.notify).not.toHaveBeenCalled()
  })

  it('出力の応答で前の組織のファイルを開かない', async () => {
    const slow = hold('/disclosure-drafts/42/export', 'POST')
    wrapper = await mountSuspended(DisclosureEdit)
    await flushPromises()
    await wrapper.get('[data-testid="disclosure-export-button"] button').trigger('click')
    await flushPromises()
    mocks.query.organizationId = '8'
    await flushPromises()
    slow.resolve({ data: { ...exported('X'), downloadUrl: 'https://example.test/old.pdf' } })
    await flushPromises()

    expect(window.open).not.toHaveBeenCalled()
    expect(mocks.notify).not.toHaveBeenCalled()
  })

  it('ダウンロードの応答で前の組織のファイルを開かない', async () => {
    const slow = hold('/disclosure-exports/70/download', 'GET')
    wrapper = await mountSuspended(DisclosureExports)
    await flushPromises()
    await click('disclosure-download-70')
    mocks.query.organizationId = '8'
    await flushPromises()
    slow.resolve({ data: { ...exported('X'), downloadUrl: 'https://example.test/old.pdf' } })
    await flushPromises()

    expect(window.open).not.toHaveBeenCalled()
  })

  it('削除の応答で新しい組織の一覧を読み直さない', async () => {
    const slow = hold('/disclosure-drafts/42', 'DELETE')
    wrapper = await mountSuspended(DisclosureIndex)
    await flushPromises()
    await click('disclosure-delete-42')
    mocks.query.organizationId = '8'
    await flushPromises()
    const calls = mocks.disclosure.mock.calls.length
    slow.resolve(undefined)
    await flushPromises()

    expect(mocks.disclosure).toHaveBeenCalledTimes(calls)
    expect(mocks.notify).not.toHaveBeenCalled()
  })
})

describe('CMP-261226-1810 期限延長ボタン（出力履歴）', () => {
  it.each([
    ['ADMIN', true],
    ['DEPUTY_ADMIN', false],
  ])('%s では表示=%s', async (role, visible) => {
    vi.resetAllMocks()
    mocks.query.organizationId = '7'
    mocks.myOrganizations.mockResolvedValue(organizations)
    mocks.getPermissions.mockResolvedValue(access(role, true))
    mocks.disclosure.mockImplementation(async (path: string) => respond(path))
    const wrapper = await mountSuspended(DisclosureExports)
    try {
      await flushPromises()
      expect(wrapper.text()).toContain('組織7の内容')
      expect(wrapper.find('[data-testid="disclosure-extend-expiry-70"]').exists()).toBe(visible)
    }
    finally {
      wrapper.unmount()
    }
  })
})
