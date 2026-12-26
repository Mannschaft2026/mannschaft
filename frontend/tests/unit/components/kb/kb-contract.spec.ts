import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import KbPageDetail from '~/components/kb/KbPageDetail.vue'
import KbPageForm from '~/components/kb/KbPageForm.vue'
import KbPageTree from '~/components/kb/KbPageTree.vue'
import de from '~/locales/de/kb.json'
import en from '~/locales/en/kb.json'
import es from '~/locales/es/kb.json'
import ja from '~/locales/ja/kb.json'
import ko from '~/locales/ko/kb.json'
import zh from '~/locales/zh/kb.json'

/**
 * ナレッジベースの FE/BE 契約（CMP-261227-0646）。useApi を差し替え、HTTP のメソッド・URL・本文まで確かめる。
 */
interface Options {
  method?: string
  body?: Record<string, unknown>
}
const { http, notice, confirm } = vi.hoisted(() => ({
  http: vi.fn(),
  notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  confirm: vi.fn(),
}))
mockNuxtImport('useApi', () => () => http)
mockNuxtImport('useNotification', () => () => notice)
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction: confirm }))

const AT = '2026-12-01T00:00:00'
const BASE = '/api/v1/teams/x/knowledge-base'
function page(id: number, over: Record<string, unknown> = {}) {
  return {
    id, scopeType: 'TEAM', scopeId: '1', parentId: null as number | null, path: `/${id}`, depth: 0, title: `頁${id}`,
    slug: `p${id}`, body: '本文' as string | null, icon: '📘' as string | null, accessLevel: 'ALL_MEMBERS', status: 'PUBLISHED',
    viewCount: 0, createdBy: 1, lastEditedBy: 1, version: 7, createdAt: AT, updatedAt: AT, ...over,
  }
}

/** `GET /pages` のような「メソッド 基底以降」ごとの応答。 */
let routes: Record<string, (options: Options) => unknown> = {}
const calls = () => http.mock.calls.map((c) => ({
  key: `${(c[1] as Options | undefined)?.method ?? 'GET'} ${String(c[0]).replace(BASE, '')}`,
  body: (c[1] as Options | undefined)?.body,
}))
const keys = () => calls().map((c) => c.key)
const ok = (data: unknown) => () => ({ data })
const fail = (status: number) => () => Promise.reject(Object.assign(new Error('x'), { statusCode: status }))

const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, {
    props: { scopeType: 'teams', scopeId: 'x', ...props },
    global: { stubs: { Dialog: Overlay, FavoriteToggleButton: true } },
  })
  await flushPromises()
}
async function openForm(props: Record<string, unknown> = {}) {
  await mount(KbPageForm, { ...props, visible: false })
  await wrapper!.setProps({ visible: true })
  await flushPromises()
}
const buttons = (label: string) => wrapper!.findAll('button').filter((b) => b.text() === label)
async function click(label: string) {
  expect(buttons(label).length, label).toBe(1)
  await buttons(label)[0]!.trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const debounced = async () => {
  await new Promise((resolve) => setTimeout(resolve, 450))
  await flushPromises()
}
const search = () => wrapper!.get('input[placeholder="ページを検索..."]')
const selects = () => wrapper!.findAllComponents({ name: 'Select' })
async function choose(index: number, value: unknown) {
  selects()[index]!.vm.$emit('update:modelValue', value)
  await flushPromises()
}

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  routes = {
    'GET /pages': ok([]),
    'GET /pages/1': ok(page(1)),
    'GET /pages/1/revisions': ok([]),
  }
  http.mockImplementation(async (url: string, options?: Options) => {
    const key = `${options?.method ?? 'GET'} ${url.replace(BASE, '')}`
    return routes[key] ? routes[key](options ?? {}) : { data: [] }
  })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('公開・アーカイブ・移動', () => {
  it('AC-3 公開・アーカイブ・再公開は PATCH で、アーカイブ済みにも公開を出す', async () => {
    routes['GET /pages/1'] = ok(page(1, { status: 'DRAFT' }))
    routes['PATCH /pages/1/publish'] = ok(page(1, { status: 'PUBLISHED' }))
    routes['PATCH /pages/1/archive'] = ok(page(1, { status: 'ARCHIVED' }))
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    await click('公開')
    await click('アーカイブ')
    await click('公開')
    expect(keys().filter((k) => k.startsWith('PATCH'))).toEqual([
      'PATCH /pages/1/publish', 'PATCH /pages/1/archive', 'PATCH /pages/1/publish',
    ])
  })

  it('AC-3 作成は slug を送らず POST する', async () => {
    await openForm()
    await wrapper!.get('input[placeholder="ページのタイトル"]').setValue(' 手順 ')
    await click('作成')
    const created = calls().find((c) => c.key === 'POST /pages')!
    expect(JSON.parse(JSON.stringify(created.body))).toEqual({ title: '手順', accessLevel: 'ALL_MEMBERS' })
  })
})

describe('検索', () => {
  const searches = () => keys().filter((k) => k.includes('/search'))

  it('AC-5 前後の空白を除いた keyword で、入力が止まってから一度だけ検索する', async () => {
    await mount(KbPageTree)
    await search().setValue('C')
    await search().setValue('  C++ ')
    await debounced()
    expect(searches()).toEqual(['GET /search?keyword=C%2B%2B'])
    await search().setValue('   ')
    await debounced()
    expect(searches()).toHaveLength(1)
  })

  it('AC-5 古い検索の応答が新しい結果を上書きしない', async () => {
    let release: (v: unknown) => void = () => {}
    routes['GET /search?keyword=old'] = () => new Promise((resolve) => { release = resolve })
    routes['GET /search?keyword=new'] = ok([page(2, { title: 'new-hit' })])
    await mount(KbPageTree)
    await search().setValue('old')
    await debounced()
    await search().setValue('new')
    await debounced()
    release({ data: [page(3, { title: 'old-hit' })] })
    await flushPromises()
    expect(text()).toContain('new-hit')
    expect(text()).not.toContain('old-hit')
  })

  it('AC-5 古いタブの応答が新しいタブを上書きしない', async () => {
    let release: (v: unknown) => void = () => {}
    routes['GET /recent'] = () => new Promise((resolve) => { release = resolve })
    routes['GET /pins'] = ok([page(2, { title: 'pinned-hit' })])
    await mount(KbPageTree)
    await click('最近')
    await click('ピン留め')
    release({ data: [page(3, { title: 'recent-hit' })] })
    await flushPromises()
    expect(text()).toContain('pinned-hit')
    expect(text()).not.toContain('recent-hit')
  })

  it('AC-5 一覧の題名は HTML として解釈させず、記号を含む語も強調する', async () => {
    const title = '<img src=x> a&b'
    routes['GET /recent'] = ok([page(2, { title })])
    routes['GET /search?keyword=%26'] = ok([page(2, { title })])
    await mount(KbPageTree)
    await click('最近')
    expect(wrapper!.find('h3 img').exists()).toBe(false)
    await search().setValue('&')
    await debounced()
    expect(wrapper!.get('h3').text()).toBe(title)
    expect(wrapper!.get('h3 mark').text()).toBe('&')
  })
})

describe('状態の絞り込み', () => {
  const pages = [
    page(1, { title: 'pub' }),
    page(2, { title: 'draft', status: 'DRAFT', parentId: 1, path: '/1/2', depth: 1 }),
    page(3, { title: 'arch', status: 'ARCHIVED' }),
  ]

  it('AC-6 管理者は状態だけで絞れ、階層でなく平らな一覧で即座に出る', async () => {
    routes['GET /pages'] = ok(pages)
    await mount(KbPageTree, { canManage: true })
    await click('フィルタ▼')
    expect(text()).not.toMatch(/作成者|期間/)
    expect(selects()).toHaveLength(1)
    const before = http.mock.calls.length
    await choose(0, 'DRAFT')
    expect(wrapper!.findAll('h3').map((h) => h.text())).toEqual(['draft'])
    await choose(0, 'ARCHIVED')
    expect(wrapper!.findAll('h3').map((h) => h.text())).toEqual(['arch'])
    expect(http.mock.calls.length).toBe(before)
    await click('フィルタをクリア')
    expect(wrapper!.findAll('h3')).toHaveLength(0)
  })

  it('AC-6 検索語の入力中は状態の欄が無効で、検索結果は絞らない', async () => {
    routes['GET /pages'] = ok(pages)
    routes['GET /search?keyword=pub'] = ok([pages[0]])
    await mount(KbPageTree, { canManage: true })
    await click('フィルタ▼')
    await choose(0, 'DRAFT')
    await search().setValue('pub')
    expect(selects()[0]!.props('disabled')).toBe(true)
    await debounced()
    expect(wrapper!.findAll('h3').map((h) => h.text())).toEqual(['pub'])
  })

  it('AC-6 管理者でなければ絞り込みを出さない', async () => {
    await mount(KbPageTree)
    expect(text()).not.toContain('フィルタ')
  })
})

describe('更新履歴', () => {
  const revision = (n: number) => ({ id: n + 10, revisionNumber: n, editorId: 1, changeSummary: null, createdAt: AT })

  it('AC-10 版番号を出し、現行版の行に復元を出さない。復元したら履歴を読み直す', async () => {
    routes['GET /pages/1/revisions'] = ok([revision(2), revision(1)])
    routes['POST /pages/1/revisions/12/restore'] = ok(page(1))
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    expect(text()).not.toContain('v7')
    await click('履歴')
    expect(text()).toMatch(/更新履歴 ?現行版.*v2.*復元.*v1.*復元/)
    expect(buttons('復元')).toHaveLength(2)
    await buttons('復元')[0]!.trigger('click')
    await flushPromises()
    expect(keys()).toContain('POST /pages/1/revisions/12/restore')
    expect(keys().filter((k) => k === 'GET /pages/1/revisions')).toHaveLength(2)
  })

  it('AC-10 履歴が 0 件でも現行版の行と案内を出す', async () => {
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    await click('履歴')
    expect(text()).toMatch(/更新履歴 ?現行版.*履歴がありません/)
    expect(buttons('復元')).toHaveLength(0)
  })
})

describe('親ページと保存', () => {
  const tree = [
    page(4, { title: '孫', parentId: 2, path: '/1/2/4', depth: 2 }),
    page(3, { title: '別' }),
    page(2, { title: '子', parentId: 1, path: '/1/2', depth: 1 }),
    page(1, { title: '親' }),
    page(10, { title: '十' }),
  ]
  const labels = () => (selects()[1]!.props('options') as { label: string, value: number | null }[])
  beforeEach(() => {
    routes['GET /pages'] = ok(tree)
    routes['PATCH /pages/2'] = ok(tree[2])
  })

  it('AC-11 親の候補を階層つきで出す', async () => {
    await openForm()
    expect(labels().map((o) => o.value)).toEqual([null, 3, 1, 2, 4, 10])
    expect(labels()[3]!.label).toMatch(/^\u00A0\u00A0\S/)
    expect(labels()[4]!.label).toMatch(/^\u00A0{4}\S/)
  })

  it('AC-11 編集では自分と子孫を候補に出さず、親を変えて保存すると更新の後に移動する', async () => {
    await openForm({ editPage: tree[2] })
    expect(labels().map((o) => o.value)).toEqual([null, 3, 1, 10])
    await choose(1, 3)
    await click('更新')
    const patches = calls().filter((c) => c.key.startsWith('PATCH'))
    expect(patches.map((c) => c.key)).toEqual(['PATCH /pages/2', 'PATCH /pages/2/move'])
    expect(patches[1]!.body).toEqual({ newParentId: 3 })
    expect(notice.success).toHaveBeenLastCalledWith('ページを更新しました')
  })

  it('AC-11 ルートへ移すときは null を送り、親を変えなければ移動しない', async () => {
    await openForm({ editPage: tree[2] })
    await click('更新')
    expect(keys()).not.toContain('PATCH /pages/2/move')
    await wrapper!.setProps({ visible: false })
    await wrapper!.setProps({ visible: true })
    await flushPromises()
    await choose(1, null)
    await click('更新')
    expect(calls().find((c) => c.key === 'PATCH /pages/2/move')!.body).toEqual({ newParentId: null })
  })

  it('移動だけ失敗したら成功扱いにせず、内容は保存した旨を出して読み直させる', async () => {
    routes['PATCH /pages/2/move'] = fail(400)
    await openForm({ editPage: tree[2] })
    await choose(1, 3)
    await click('更新')
    expect(notice.success).not.toHaveBeenCalled()
    expect(notice.error).toHaveBeenLastCalledWith('内容は保存しましたが、移動に失敗しました')
    expect(wrapper!.emitted('saved')).toHaveLength(1)
    expect(wrapper!.emitted('update:visible')).toContainEqual([false])
  })

  it('AC-12 本文とアイコンを空にすると空文字を送る', async () => {
    await openForm({ editPage: tree[2] })
    await wrapper!.get('input[placeholder="📄"]').setValue('')
    await wrapper!.get('textarea').setValue('')
    await click('更新')
    expect(calls().find((c) => c.key === 'PATCH /pages/2')!.body).toMatchObject({ body: '', icon: '', version: 7 })
  })

  it('版の不一致は専用の文言で知らせ、入力を残して読み直させる', async () => {
    routes['PATCH /pages/2'] = fail(409)
    await openForm({ editPage: tree[2] })
    await choose(1, 3)
    await click('更新')
    expect(notice.error).toHaveBeenLastCalledWith('ほかの人がこのページを更新しました。閉じて最新の内容を確かめてから、編集し直してください')
    expect(keys()).not.toContain('PATCH /pages/2/move')
    expect(wrapper!.emitted('stale')).toHaveLength(1)
    expect(wrapper!.find('[role="dialog"]').exists()).toBe(true)
  })
})

describe('削除', () => {
  it('AC-13 確認を挟み、取り消すと何も送らない。子ページも消えることを書く', async () => {
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    await click('削除')
    const options = confirm.mock.calls[0]![0] as { header: string, message: string, onAccept: () => Promise<void> }
    expect(options.header).toBe('ページの削除')
    expect(options.message).toContain('子ページ')
    expect(keys().filter((k) => k.startsWith('DELETE'))).toEqual([])
    await options.onAccept()
    await flushPromises()
    expect(keys()).toContain('DELETE /pages/1')
    expect(wrapper!.emitted('deleted')).toHaveLength(1)
  })

  it.each([ja, en, zh, ko, es, de])('AC-13 確認の見出しと本文が各言語にある（%#）', (messages) => {
    expect(messages.kb.detail.delete_confirm_title).toBeTruthy()
    expect(messages.kb.detail.delete_confirm_message).toBeTruthy()
  })
})

describe('ピン留めとブックマーク', () => {
  it('AC-14 設定済みのページは設定済みに見え、公開の応答では上書きしない', async () => {
    routes['GET /pages/1'] = ok(page(1, { status: 'DRAFT', pinned: true, favorited: true }))
    routes['PATCH /pages/1/publish'] = ok(page(1, { pinned: null, favorited: null }))
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    await click('公開')
    expect(buttons('ピン解除')).toHaveLength(1)
    await click('ブックマーク解除')
    expect(keys()).toContain('DELETE /pages/1/favorite')
  })

  it('AC-14 ページを切り替えると前のページの状態が残らない', async () => {
    routes['GET /pages/1'] = ok(page(1, { pinned: true, favorited: true }))
    routes['GET /pages/2'] = fail(404)
    routes['GET /pages/3'] = ok(page(3, { pinned: false, favorited: false }))
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    await wrapper!.setProps({ pageId: 2 })
    await flushPromises()
    expect(text()).not.toContain('頁1')
    await wrapper!.setProps({ pageId: 3 })
    await flushPromises()
    expect(buttons('ピン留め')).toHaveLength(1)
    expect(buttons('ブックマーク')).toHaveLength(1)
  })

  it('詳細の取得に失敗しても一覧へ戻れる', async () => {
    routes['GET /pages/1'] = fail(404)
    await mount(KbPageDetail, { pageId: 1 })
    expect(text()).toContain('ページの取得に失敗しました')
    await click('一覧へ戻る')
    expect(wrapper!.emitted('back')).toHaveLength(1)
  })
})

describe('ツリー', () => {
  it('AC-19 親が応答に無いページは最上位に出る', async () => {
    routes['GET /pages'] = ok([page(5, { title: '迷子', parentId: 99, path: '/99/5', depth: 1 })])
    await mount(KbPageTree)
    expect(text()).toContain('迷子')
    expect(wrapper!.get('[style*="padding-left"]').attributes('style')).toContain('padding-left: 12px')
  })
})

describe('拒否と取得失敗（空の一覧と取り違えない）', () => {
  const failWith = (status: number | undefined, code?: string) => () => Promise.reject(
    Object.assign(new Error('x'), { statusCode: status, data: code ? { error: { code } } : undefined }),
  )
  const errorState = () => wrapper!.find('[data-testid="load-error-state"]')
  const notFound = () => useState<boolean>('scope-not-found').value
  const empty = 'ページがありません'

  beforeEach(() => {
    useState('scope-not-found').value = false
  })

  it.each([
    [undefined, 'GET /pages'],
    ['最近', 'GET /recent'],
    ['ピン留め', 'GET /pins'],
    ['お気に入り', 'GET /favorites'],
  ])('一覧（%s）のスコープの拒否は「見つかりません」へ回し、トーストも空表示も出さない', async (tab, key) => {
    routes[key] = failWith(403, 'COMMON_002')
    await mount(KbPageTree)
    if (tab) await click(tab)
    expect(notFound()).toBe(true)
    expect(notice.error).not.toHaveBeenCalled()
    expect(errorState().exists()).toBe(false)
    expect(text()).not.toContain(empty)
  })

  it('検索のスコープの拒否（404）も「見つかりません」へ回す', async () => {
    routes['GET /search?keyword=a'] = failWith(404)
    await mount(KbPageTree)
    await search().setValue('a')
    await debounced()
    expect(notFound()).toBe(true)
    expect(notice.error).not.toHaveBeenCalled()
    expect(text()).not.toContain(empty)
  })

  it.each([
    ['500', 500, undefined],
    ['通信断', undefined, undefined],
    ['機能の閉鎖', 403, 'FEATURE_GATE_001'],
  ])('%sはエラー表示にして、空表示を出さない', async (_name, status, code) => {
    routes['GET /pages'] = failWith(status, code)
    await mount(KbPageTree)
    expect(errorState().exists()).toBe(true)
    expect(text()).not.toContain(empty)
    expect(notFound()).toBe(false)
    expect(notice.error).toHaveBeenCalledTimes(1)
  })

  it('再試行で取り直して成功すると、エラー表示が消えて一覧が出る', async () => {
    routes['GET /pages'] = failWith(500)
    await mount(KbPageTree)
    routes['GET /pages'] = ok([page(2)])
    await wrapper!.get('[data-testid="load-error-state-retry"]').trigger('click')
    await flushPromises()
    expect(errorState().exists()).toBe(false)
    expect(text()).toContain('頁2')
  })

  it('タブ切替と検索で取り直して成功しても、エラー表示は消える', async () => {
    routes['GET /pages'] = failWith(500)
    await mount(KbPageTree)
    await click('最近')
    expect(errorState().exists()).toBe(false)
    expect(text()).toContain(empty)
    await click('ページツリー')
    expect(errorState().exists()).toBe(true)
    await search().setValue('a')
    await debounced()
    expect(errorState().exists()).toBe(false)
  })

  it('古い要求の失敗は、新しい結果を上書きしない', async () => {
    let reject: (e: unknown) => void = () => {}
    routes['GET /pages'] = () => new Promise((_resolve, r) => { reject = r })
    routes['GET /recent'] = ok([page(2)])
    await mount(KbPageTree)
    await click('最近')
    reject(Object.assign(new Error('x'), { statusCode: 403 }))
    await flushPromises()
    expect(notFound()).toBe(false)
    expect(errorState().exists()).toBe(false)
    expect(text()).toContain('頁2')
  })

  it('成功して0件なら、従来の空表示', async () => {
    await mount(KbPageTree)
    expect(text()).toContain(empty)
    expect(errorState().exists()).toBe(false)
  })

  it('詳細のスコープの拒否（COMMON_002）は「見つかりません」へ回し、失敗の表示を出さない', async () => {
    routes['GET /pages/1'] = failWith(403, 'COMMON_002')
    await mount(KbPageDetail, { pageId: 1 })
    expect(notFound()).toBe(true)
    expect(notice.error).not.toHaveBeenCalled()
    expect(text()).not.toContain('ページの取得に失敗しました')
  })

  it.each([
    [403, 'KB_002'],
    [404, 'KB_001'],
  ])('詳細の %i %s はページ単位の失敗として、一覧へ戻る導線を出す', async (status, code) => {
    routes['GET /pages/1'] = failWith(status, code)
    await mount(KbPageDetail, { pageId: 1 })
    expect(notFound()).toBe(false)
    expect(notice.error).toHaveBeenCalledWith('ページの取得に失敗しました')
    expect(text()).toContain('ページの取得に失敗しました')
    expect(buttons('一覧へ戻る')).toHaveLength(1)
  })
})
