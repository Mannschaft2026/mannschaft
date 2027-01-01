// @vitest-environment nuxt
/**
 * CMP-261231-0025: ブログ編集画面の離脱前の確認。
 *
 * 画面を実際に動かし、ページ内の遷移（window.confirm）とブラウザの離脱（beforeunload）の両方を見る。
 * - vue-router の onBeforeRouteLeave / onBeforeRouteUpdate は RouterView の下でしか登録されないので、本物の
 *   vue-router と本物の NuxtPage（params が変わると画面を作り直す）の下に編集画面を置き、router.push で実発火させる。
 * - 差し替えるのは外部境界（API・メディア送信・通知・確認ダイアログ）だけ。useBlogEditVersion 等は本物。
 * - 「出ない」の検査は、同じテストの中で「出るべき状態では出る」ことも確かめて空振りを防ぐ。
 */
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h, provide, reactive } from 'vue'
import {
  createMemoryHistory, createRouter, routeLocationKey, routerKey, routerViewLocationKey, type Router,
} from 'vue-router'
import { NuxtPage } from '#components'
import BlogEditPage from '~/pages/blog/posts/[id]/edit.vue'
import { confirmUnsavedBeforeLogout } from '~/composables/useUnsavedChangesGuard'
import BlogVisibilitySelect from '~/components/blog/BlogVisibilitySelect.vue'

const A = 10
const B = 77
const EDIT_A = `/blog/posts/${A}/edit`
const EDIT_B = `/blog/posts/${B}/edit`

const external = vi.hoisted(() => ({
  api: vi.fn(),
  error: vi.fn(),
  uploadImage: vi.fn(),
  uploadVideo: vi.fn(),
  confirm: vi.fn<(message?: string) => boolean>(),
  /** テスト中の vue-router（navigateTo の遷移先）。 */
  push: null as null | ((to: string) => Promise<unknown>),
  /** ログイン中の利用者（beforeEach で reactive を入れる。null はログアウト・失効後）。 */
  auth: null as null | { currentUser: { id: number } | null, isSystemAdmin: boolean, loadFromStorage: () => void },
}))
mockNuxtImport('useApi', () => () => external.api)
mockNuxtImport('useAuthStore', () => () => external.auth
  ?? { currentUser: { id: 1 }, isSystemAdmin: false, loadFromStorage: vi.fn() })
mockNuxtImport('useNotification', () => () => ({
  success: vi.fn(), info: vi.fn(), error: external.error, warn: vi.fn(),
}))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), handleError: vi.fn() }))
mockNuxtImport('useBlogMediaApi', () => () => ({
  uploadImage: external.uploadImage, uploadVideo: external.uploadVideo,
}))
// 自動遷移（公開・削除・複製の後）も本物の vue-router へ流し、離脱の確認が実際に出るかを見る
mockNuxtImport('navigateTo', () => (to: string) => external.push?.(to) ?? Promise.resolve())
// 複製の確認ダイアログ（PrimeVue）は「複製」を押した扱いにする
mockNuxtImport('useConfirm', () => () => ({ require: (o: { accept?: () => unknown }) => o.accept?.() }))

// ---- 文言（素の JSON から読む） ----
type Messages = { [key: string]: string | Messages | undefined }
function jaText(file: string, path: string): string | undefined {
  const raw = readFileSync(resolve(process.cwd(), `app/locales/ja/${file}.json`), 'utf-8').replace(/^\uFEFF/, '')
  let node: string | Messages | undefined = JSON.parse(raw) as Messages
  for (const key of path.split('.')) node = typeof node === 'object' ? node[key] : undefined
  return typeof node === 'string' ? node : undefined
}
const UNSAVED_TEXT = jaText('common', 'common.unsavedChanges.confirmLeave')!
const DELETE_TEXT = jaText('blog_pages', 'blog_pages.edit.delete_confirm')!
const RELOAD_TEXT = jaText('common', 'blog.post.versionConflictReloadConfirm')!
const PENDING_KEY = 'blog.leaveGuard.pendingConfirm'

// ---- 擬似 BE ----
type Opts = { method?: string, body?: Record<string, unknown> }
type Op = 'load' | 'put' | 'autoSave' | 'issue' | 'revoke' | 'toggle' | 'publish' | 'review' | 'announce' | 'other'
interface Post { title: string, body: string, status: string, visibility: string, personal: boolean, identity: string, version: number }
let posts: Record<number, Post>
const calls: Op[] = []
const countOf = (op: Op) => calls.filter(c => c === op).length
/** 次の 1 回の応答を止める・失敗させる仕掛け（登録順に消費する）。 */
let interceptors: { op: Op, wait: () => Promise<void> }[] = []

function opOf(path: string, method: string): Op {
  if (path.endsWith('/edit-source')) return 'load'
  if (method === 'PUT') return 'put'
  if (path.endsWith('/auto-save')) return 'autoSave'
  if (path.endsWith('/preview-token')) return method === 'POST' ? 'issue' : 'revoke'
  if (path.endsWith('/public-visible')) return 'toggle'
  if (path.endsWith('/publish')) return 'publish'
  if (path.endsWith('/self-review')) return 'review'
  if (path.includes('announcement')) return 'announce'
  return 'other'
}
/** 次の op の応答を、release / fail を呼ぶまで返さない。 */
function hold(op: Op) {
  let release!: () => void
  let fail!: (e: unknown) => void
  const wait = new Promise<void>((res, rej) => { release = res; fail = rej })
  interceptors.push({ op, wait: () => wait })
  return {
    release: async () => { release(); await settle() },
    fail: async (e: unknown) => { fail(e); await settle() },
  }
}
function failNext(op: Op, error: unknown) {
  interceptors.push({ op, wait: () => Promise.reject(error) })
}
const httpError = (status: number, code?: string) =>
  Object.assign(new Error(`HTTP ${status}`), { statusCode: status, data: code ? { error: { code } } : undefined })
const networkError = () => new TypeError('Failed to fetch')

const postResponse = (id: number) => {
  const p = posts[id]!
  return {
    data: {
      id,
      identity: p.identity,
      content: { title: p.title, body: p.body, slug: `s${id}` },
      meta: { status: p.status, visibility: p.visibility },
      scope: { teamId: p.personal ? null : 5, organizationId: null, authorId: 1, teamSlug: p.personal ? null : 'tokyo' },
      audit: { version: p.version },
    },
  }
}
async function fakeApi(path: string, opts?: Opts) {
  const op = opOf(path, opts?.method ?? 'GET')
  calls.push(op)
  const at = interceptors.findIndex(i => i.op === op)
  if (at >= 0) await interceptors.splice(at, 1)[0]!.wait()
  if (path.endsWith('/duplicate')) return postResponse(B)
  if (op === 'announce') return { data: { id: 1 } }
  const id = Number(/\/posts\/(\d+)/.exec(path)?.[1])
  const p = posts[id]!
  if (op === 'load' || op === 'other') return postResponse(id)
  if (op === 'put' || op === 'autoSave') {
    if (opts?.body?.version !== p.version) throw httpError(409)
    p.title = String(opts.body.title)
    p.body = String(opts.body.body)
  }
  p.version += 1
  if (op === 'issue' || op === 'revoke') {
    return { data: { postId: id, version: p.version, previewUrl: 'https://example.com/blog/preview/tok', expiresAt: '2026-12-31T10:00:00+09:00' } }
  }
  if (op === 'toggle') return { data: { publicVisible: false, version: p.version } }
  return postResponse(id)
}

// ---- 画面 ----
const EditorStub = defineComponent({
  props: { modelValue: { type: String, default: '' } },
  emits: ['update:modelValue'],
  setup: (props, { emit }) => () => h('textarea', {
    'data-testid': 'body',
    'value': props.modelValue,
    'onInput': (e: Event) => emit('update:modelValue', (e.target as HTMLTextAreaElement).value),
  }),
})
/** 公開表示の切替。画面が渡す submit をそのまま呼び、失敗は実物と同じく error で親へ知らせる。 */
const ToggleStub = defineComponent({
  props: { submit: { type: Function, required: true } },
  emits: ['error'],
  setup: (props, { emit }) => () => h('button', {
    'data-testid': 'toggle',
    'onClick': async () => {
      try {
        await (props.submit as (v: boolean) => Promise<unknown>)(false)
      }
      catch {
        emit('error', '切替に失敗')
      }
    },
  }, 'toggle'),
})
const stubs = { PageLoading: true, MarkdownEditor: EditorStub, AnnouncementToggle: true, PublicVisibleToggle: ToggleStub }

/** 画面の作り直し・Suspense・連鎖する Promise を最後まで進める。 */
async function settle() {
  for (let i = 0; i < 5; i++) await flushPromises()
}

const wrappers: VueWrapper[] = []
async function open(path = EDIT_A): Promise<{ page: VueWrapper, router: Router }> {
  const empty = (name: string) => defineComponent({ name, setup: () => () => h('div', { 'data-testid': 'elsewhere' }, name) })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/blog/posts/:id()/edit', component: BlogEditPage },
      { path: '/other', component: empty('OtherPage') },
      { path: '/dashboard', component: empty('DashboardPage') },
      { path: '/teams/:slug()/blog', component: empty('TeamBlogPage') },
    ],
  })
  await router.push(path)
  external.push = to => router.push(to)
  const Root = defineComponent({
    setup() {
      const current = router.currentRoute
      provide(routerKey, router)
      provide(routerViewLocationKey, current)
      provide(routeLocationKey, reactive({
        path: computed(() => current.value.path),
        params: computed(() => current.value.params),
        query: computed(() => current.value.query),
      }) as never)
      return () => h('div', [h(NuxtPage)])
    },
  })
  const page = await mountSuspended(Root, { global: { stubs } }) as unknown as VueWrapper
  wrappers.push(page)
  await settle()
  return { page, router }
}

const titleInput = (page: VueWrapper) =>
  page.find<HTMLInputElement>(`input[placeholder="${jaText('blog_pages', 'blog_pages.edit.title_placeholder')}"]`)
const bodyInput = (page: VueWrapper) => page.find<HTMLTextAreaElement>('[data-testid="body"]')
async function type(page: VueWrapper, field: 'title' | 'body', value: string) {
  await (field === 'title' ? titleInput(page) : bodyInput(page)).setValue(value)
}
const valueOf = (page: VueWrapper, field: 'title' | 'body') =>
  (field === 'title' ? titleInput(page) : bodyInput(page)).element.value
async function pressSave(page: VueWrapper) {
  await titleInput(page).trigger('keydown', { key: 's', ctrlKey: true })
  await settle()
}
async function tickAutoSave() {
  await vi.advanceTimersByTimeAsync(30_000)
  await settle()
}
async function click(page: VueWrapper, testId: string) {
  await page.find(`[data-testid="${testId}"]`).trigger('click')
  await settle()
}
async function clickLabel(page: VueWrapper, label: string) {
  const button = page.findAll('button').find(b => b.text().includes(label))
  if (!button) throw new Error(`ボタンが無い: ${label}`)
  await button.trigger('click')
  await settle()
}
async function changeVisibility(page: VueWrapper, value: string) {
  page.findComponent(BlogVisibilitySelect).vm.$emit('update:modelValue', value)
  await settle()
}
async function selectFile(page: VueWrapper, accept: string, file: File) {
  const input = page.find(`input[accept="${accept}"]`)
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  await input.trigger('change')
  await settle()
}

// ---- 離脱の観測 ----
/** ブラウザの離脱（リロード・タブを閉じる）で警告が出るか。 */
function warnsOnUnload(): boolean {
  const event = new Event('beforeunload', { cancelable: true })
  window.dispatchEvent(event)
  return event.defaultPrevented
}
const confirmTexts = () => external.confirm.mock.calls.map(([message]) => message)

/** 離脱しようとすると警告・確認が 1 回ずつ出て、取り消すと留まることを確かめ、確認の文言を返す。 */
async function expectGuarded(router: Router, when: string): Promise<string | undefined> {
  const from = router.currentRoute.value.fullPath
  external.confirm.mockClear()
  external.confirm.mockReturnValue(false)
  expect(warnsOnUnload(), `${when}: beforeunload の警告が出る`).toBe(true)
  await router.push('/other')
  await settle()
  expect(confirmTexts(), `${when}: 遷移の確認が 1 回出る`).toHaveLength(1)
  expect(router.currentRoute.value.fullPath, `${when}: 取り消すと遷移しない`).toBe(from)
  return confirmTexts()[0]
}
async function expectUnsavedGuard(router: Router, when: string) {
  expect(await expectGuarded(router, when), `${when}: 未保存の文言`).toBe(UNSAVED_TEXT)
}
/** 未保存の入力が無く、送信中・アップロード中だけのときの確認（文言が未保存のものと違う）。 */
async function expectPendingGuard(router: Router, when: string) {
  const text = await expectGuarded(router, when)
  expect(text?.trim(), `${when}: 文言が空でない`).toBeTruthy()
  expect(text, `${when}: 未保存の文言ではない`).not.toBe(UNSAVED_TEXT)
  expect(text, `${when}: キー名のままではない`).not.toBe(PENDING_KEY)
  expect(text, `${when}: 送信中の文言`).toBe(jaText('common', PENDING_KEY))
}
/** beforeunload の警告が出ない（画面に留まったまま確かめる）。 */
function expectNoWarning(when: string) {
  expect(warnsOnUnload(), `${when}: beforeunload の警告が出ない`).toBe(false)
}
/** 警告も確認も出ずに、別ページへ離れられる。 */
async function expectLeavesFreely(router: Router, when: string) {
  expectNoWarning(when)
  external.confirm.mockClear()
  external.confirm.mockReturnValue(false)
  await router.push('/other')
  await settle()
  expect(confirmTexts(), `${when}: 遷移の確認が出ない`).toEqual([])
  expect(router.currentRoute.value.path, `${when}: 遷移する`).toBe('/other')
}

const SAVES = [
  { name: '保存(PUT)', op: 'put', run: pressSave },
  { name: '自動保存', op: 'autoSave', run: () => tickAutoSave() },
] as const satisfies readonly { name: string, op: Op, run: (page: VueWrapper) => Promise<void> }[]

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  localStorage.removeItem('blog-autosave-enabled')
  calls.length = 0
  interceptors = []
  const base: Post = { title: '題', body: '本文', status: 'DRAFT', visibility: 'PUBLIC', personal: false, identity: 'REAL_NAME', version: 1 }
  posts = { [A]: { ...base }, [B]: { ...base, title: '題（コピー）' } }
  external.api.mockReset().mockImplementation(fakeApi)
  external.error.mockReset()
  external.uploadImage.mockReset()
  external.uploadVideo.mockReset()
  external.confirm.mockReset().mockReturnValue(false)
  external.auth = reactive({ currentUser: { id: 1 }, isSystemAdmin: false, loadFromStorage: vi.fn() })
  vi.stubGlobal('confirm', external.confirm)
  window.confirm = external.confirm
})
afterEach(async () => {
  for (const w of wrappers.splice(0)) w.unmount()
  await settle()
  external.push = null
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  vi.useRealTimers()
})

describe('AC-1 未保存の入力があるとき', () => {
  it.each(['title', 'body'] as const)('CMP-261231-0025 AC-1: %s を変えて未保存なら警告と確認が出て、取り消すと入力が残り、承諾すると遷移する', async (field) => {
    const { page, router } = await open()
    await type(page, field, '書きかけ')

    await expectUnsavedGuard(router, '入力後')
    expect(valueOf(page, field)).toBe('書きかけ')

    external.confirm.mockClear()
    external.confirm.mockReturnValue(true)
    await router.push('/other')
    await settle()
    expect(confirmTexts()).toEqual([UNSAVED_TEXT])
    expect(router.currentRoute.value.path).toBe('/other')
    expect(page.find('[data-testid="elsewhere"]').exists()).toBe(true)
  })
})

describe('AC-2 変更が無いとき', () => {
  it.each(['title', 'body'] as const)('CMP-261231-0025 AC-2: 開いただけでは出ず、%s を変えると出て、元の値に戻すと出ない', async (field) => {
    const { page, router } = await open()
    expectNoWarning('開いただけ')
    const original = valueOf(page, field)
    await type(page, field, '変更')
    await expectUnsavedGuard(router, '変更後')
    await type(page, field, original)
    await expectLeavesFreely(router, '元に戻した後')
  })

  it.each(['.', ''])('CMP-261231-0025 AC-2: 本文が空の記事（BE の値「%s」）は開いただけでは出ず、書いて消しても出ない', async (stored) => {
    posts[A]!.body = stored
    const { page, router } = await open()
    expect(valueOf(page, 'body')).toBe('')
    expectNoWarning('開いただけ')
    await type(page, 'body', '書いた')
    await expectUnsavedGuard(router, '書いた後')
    await type(page, 'body', '.')
    expectNoWarning('「.」は空本文と同じ')
    await type(page, 'body', '')
    await expectLeavesFreely(router, '消した後')
  })
})

describe('AC-3 保存に成功した後', () => {
  it.each(SAVES)('CMP-261231-0025 AC-3: $name が成功した後は出ず、保存前の値へ戻すと出る', async ({ op, run }) => {
    const { page, router } = await open()
    await type(page, 'title', '新しい題')
    await type(page, 'body', '')
    await expectUnsavedGuard(router, '保存前')

    await run(page)
    expect(countOf(op)).toBe(1)
    expectNoWarning('保存後')

    await type(page, 'title', '題')
    await expectUnsavedGuard(router, '保存前の値に戻した後')
    await type(page, 'title', '新しい題')
    await expectLeavesFreely(router, '保存した値')
  })
})

describe('AC-4 応答待ちの間の入力', () => {
  it.each(SAVES)('CMP-261231-0025 AC-4: $name の応答待ち中に追加入力したら、応答の前も後も出る', async ({ op, run }) => {
    const { page, router } = await open()
    await type(page, 'body', '一回目')
    const held = hold(op)
    await run(page)
    expect(countOf(op)).toBe(1)
    await type(page, 'body', '一回目と追記')
    await expectUnsavedGuard(router, '応答前')
    await held.release()
    await expectUnsavedGuard(router, '応答後')
    // 送信した内容は保存済みになっている
    await type(page, 'body', '一回目')
    await expectLeavesFreely(router, '送信した内容に戻した後')
  })

  it.each(SAVES)('CMP-261231-0025 AC-4: $name の応答待ち中に元の値へ戻しても、応答の前も後も出る', async ({ op, run }) => {
    const { page, router } = await open()
    await type(page, 'body', '送った内容')
    const held = hold(op)
    await run(page)
    await type(page, 'body', '本文')
    await expectGuarded(router, '応答前')
    await held.release()
    await expectUnsavedGuard(router, '応答後')
  })

  it('CMP-261231-0025 AC-4: 順番待ちの保存に合流したときは、実際に送った時点の内容だけを保存済みとみなす', async () => {
    const { page, router } = await open()
    await type(page, 'body', '一')
    const first = hold('put')
    await pressSave(page)
    await type(page, 'body', '一二')
    await pressSave(page) // 順番待ち
    await type(page, 'body', '一二三')
    await pressSave(page) // 順番待ちの保存に合流
    await type(page, 'body', '一二三四')
    const second = hold('put')
    await first.release() // ここで 2 本目が「一二三四」を送る
    expect(countOf('put')).toBe(2)
    await type(page, 'body', '一二三四五')
    await second.release()

    expect(countOf('put')).toBe(2)
    expect(posts[A]!.body).toBe('一二三四')
    await expectUnsavedGuard(router, '送信後の追記が残っている')
    await type(page, 'body', '一二三四')
    await expectLeavesFreely(router, '送った内容')
  })
})

describe('AC-5 保存に失敗したとき', () => {
  const FAILURES: [string, () => unknown][] = [
    ['400', () => httpError(400)],
    ['500', () => httpError(500)],
    ['通信失敗', networkError],
    ['409（競合）', () => httpError(409, 'CMS_009')],
  ]
  it.each([
    ...SAVES.flatMap(s => FAILURES.map(([label, error]) => ({ ...s, label, error }))),
    { ...SAVES[1], label: '409 CMS_030（公開中）', error: () => httpError(409, 'CMS_030') },
  ])('CMP-261231-0025 AC-5: $name が $label で失敗したら出続ける', async ({ op, run, error }) => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined)
    const { page, router } = await open()
    await type(page, 'body', '消えては困る')
    failNext(op, error())
    await run(page)
    expect(countOf(op)).toBe(1)
    await expectUnsavedGuard(router, '失敗後')
    expect(valueOf(page, 'body')).toBe('消えては困る')
  })
})

const OPERATIONS: { name: string, op: Op, run: (page: VueWrapper) => Promise<void> }[] = [
  { name: '保存', op: 'put', run: pressSave },
  { name: 'リンク発行', op: 'issue', run: p => click(p, 'blog-preview-issue') },
  { name: 'リンク無効化', op: 'revoke', run: p => click(p, 'blog-preview-revoke') },
  { name: '公開表示の切替', op: 'toggle', run: p => click(p, 'toggle') },
]

describe('AC-6 送信中・順番待ち', () => {
  it.each(OPERATIONS)('CMP-261231-0025 AC-6: 入力が無くても $name の通信中は送信中の文言で出て、終われば出ない', async ({ op, run }) => {
    const { page, router } = await open()
    const held = hold(op)
    await run(page)
    expect(countOf(op)).toBe(1)
    await expectPendingGuard(router, '通信中')
    await held.release()
    await expectLeavesFreely(router, '終わった後')
  })

  it.each(OPERATIONS)('CMP-261231-0025 AC-6: 入力が無ければ、$name が失敗して終わった後も出ない', async ({ op, run }) => {
    const { page, router } = await open()
    const held = hold(op)
    await run(page)
    await expectPendingGuard(router, '通信中')
    await held.fail(httpError(500))
    await expectLeavesFreely(router, '失敗した後')
  })

  it('CMP-261231-0025 AC-6: 先の通信が終わっても、順番待ちの操作が終わるまで出る', async () => {
    const { page, router } = await open()
    const save = hold('put')
    const issue = hold('issue')
    await pressSave(page)
    await click(page, 'blog-preview-issue')
    expect(countOf('issue')).toBe(0) // 順番待ち
    await expectPendingGuard(router, '保存中')
    await save.release()
    expect(countOf('issue')).toBe(1)
    await expectPendingGuard(router, '発行中')
    await issue.release()
    await expectLeavesFreely(router, '全部終わった後')
  })

  it('CMP-261231-0025 AC-6: 通信中でも未保存の入力があれば、未保存の文言で出る', async () => {
    const { page, router } = await open()
    const held = hold('issue')
    await click(page, 'blog-preview-issue')
    await expectPendingGuard(router, '入力前')
    await type(page, 'title', '書きかけ')
    await expectUnsavedGuard(router, '入力後')
    await held.release()
    await expectUnsavedGuard(router, '通信の終了後')
  })
})

describe('AC-7 変更のない自動保存', () => {
  it('CMP-261231-0025 AC-7: 応答待ちだけなら出ず、後ろにリンク発行が並べば送信中の文言で出る', async () => {
    const { page, router } = await open()
    const auto = hold('autoSave')
    const issue = hold('issue')
    await tickAutoSave()
    expect(countOf('autoSave')).toBe(1)
    expectNoWarning('自動保存の応答待ちだけ')
    await click(page, 'blog-preview-issue')
    await expectPendingGuard(router, '発行が順番待ち')
    await auto.release()
    expect(countOf('issue')).toBe(1)
    await expectPendingGuard(router, '発行中')
    await issue.release()
    await expectLeavesFreely(router, '全部終わった後')
  })

  it('CMP-261231-0025 AC-7: 応答待ちだけなら確認なしで遷移でき、応答待ち中に入力すれば出る', async () => {
    const { page, router } = await open()
    const auto = hold('autoSave')
    await tickAutoSave()
    await type(page, 'body', '本文と追記')
    await expectUnsavedGuard(router, '応答待ち中の入力')
    await type(page, 'body', '本文')
    expect(countOf('autoSave')).toBe(1)
    await expectLeavesFreely(router, '応答待ちだけ')
    await auto.release()
  })
})

describe('AC-8 公開範囲', () => {
  beforeEach(() => {
    posts[A]!.personal = true
  })

  it('CMP-261231-0025 AC-8: 変えて未保存なら出て、自動保存の成功では消えず、PUT の成功で消える', async () => {
    const { page, router } = await open()
    expectNoWarning('開いただけ')
    await changeVisibility(page, 'PRIVATE')
    await expectUnsavedGuard(router, '変更後')
    await tickAutoSave()
    expect(countOf('autoSave')).toBe(1)
    await expectUnsavedGuard(router, '自動保存の後')
    await pressSave(page)
    expect(countOf('put')).toBe(1)
    await expectLeavesFreely(router, '保存の後')
  })

  it('CMP-261231-0025 AC-8: 匿名の FOLLOWERS_ONLY を PRIVATE に倒しただけでは出ず、自分で選べば出る', async () => {
    posts[A]!.visibility = 'FOLLOWERS_ONLY'
    posts[A]!.identity = 'SOCIAL_PROFILE'
    const { page, router } = await open()
    expect(page.find('[data-testid="blog-visibility-downgraded-notice"]').exists()).toBe(true)
    expectNoWarning('倒しただけ')
    await changeVisibility(page, 'PUBLIC')
    await expectUnsavedGuard(router, '自分で選んだ後')
    await pressSave(page)
    await expectLeavesFreely(router, '保存の後')
  })
})

describe('AC-9 メディアのアップロード中', () => {
  const MEDIA = [
    { name: '画像', accept: 'image/*', api: external.uploadImage, file: () => new File(['x'], 'p.png', { type: 'image/png' }) },
    { name: '動画', accept: 'video/mp4,video/webm', api: external.uploadVideo, file: () => new File(['x'], 'c.mp4', { type: 'video/mp4' }) },
  ]
  function holdUpload(api: typeof external.uploadImage) {
    let done!: (v: { fileKey: string }) => void
    let fail!: (e: unknown) => void
    api.mockReturnValueOnce(new Promise((res, rej) => { done = res; fail = rej }))
    return {
      done: async () => { done({ fileKey: 'blog/TEAM/5/x' }); await settle() },
      fail: async () => { fail(httpError(500)); await settle() },
    }
  }

  it.each(MEDIA)('CMP-261231-0025 AC-9: $name のアップロード中は出て、失敗して終わり入力も無ければ出ない', async ({ accept, api, file }) => {
    const { page, router } = await open()
    const upload = holdUpload(api)
    await selectFile(page, accept, file())
    expect(api).toHaveBeenCalledTimes(1)
    await expectPendingGuard(router, 'アップロード中')
    await upload.fail()
    await expectLeavesFreely(router, '失敗した後')
  })

  it.each(MEDIA)('CMP-261231-0025 AC-9: $name のアップロードが成功すると本文へ挿入され、未保存の入力として出る', async ({ accept, api, file }) => {
    const { page, router } = await open()
    const upload = holdUpload(api)
    await selectFile(page, accept, file())
    await expectPendingGuard(router, 'アップロード中')
    await upload.done()
    expect(valueOf(page, 'body')).toContain('blog/TEAM/5/x')
    await expectUnsavedGuard(router, '挿入後')
  })

  it('CMP-261231-0025 AC-9: アップロード中に最新の内容を読み込み直しても、終わった後に出続けない', async () => {
    const { page, router } = await open()
    posts[A]!.version = 5 // 他で更新された
    await pressSave(page)
    const upload = holdUpload(external.uploadImage)
    await selectFile(page, 'image/*', new File(['x'], 'p.png', { type: 'image/png' }))
    await expectPendingGuard(router, 'アップロード中')
    external.confirm.mockReturnValue(true)
    await page.find('[data-testid="blog-version-conflict"]').find('button').trigger('click')
    await settle()
    expect(countOf('load')).toBe(2)
    await upload.fail()
    await expectLeavesFreely(router, '終わった後')
  })
})

describe('AC-10 編集画面どうしの遷移', () => {
  it('CMP-261231-0025 AC-10: 別記事の編集画面への遷移で確認が 1 回だけ出て、取り消すと入力が残り、承諾すると移る', async () => {
    const { page, router } = await open()
    await type(page, 'title', '書きかけ')
    await router.push(EDIT_B)
    await settle()
    expect(confirmTexts()).toEqual([UNSAVED_TEXT])
    expect(router.currentRoute.value.path).toBe(EDIT_A)
    expect(valueOf(page, 'title')).toBe('書きかけ')

    external.confirm.mockClear()
    external.confirm.mockReturnValue(true)
    await router.push(EDIT_B)
    await settle()
    expect(confirmTexts()).toEqual([UNSAVED_TEXT])
    expect(router.currentRoute.value.path).toBe(EDIT_B)
    expect(valueOf(page, 'title')).toBe('題（コピー）')

    // 移った先は未変更なので出ない。変えれば出る
    expectNoWarning('移った先')
    await type(page, 'title', 'B の書きかけ')
    await expectUnsavedGuard(router, '移った先の入力後')
  })

  it('CMP-261231-0025 AC-10: 複製の後の自動遷移でも、未保存の入力があれば確認が 1 回だけ出る', async () => {
    const { page, router } = await open()
    await type(page, 'body', '書きかけ')
    await click(page, 'blog-duplicate-button')
    expect(confirmTexts()).toEqual([UNSAVED_TEXT])
    expect(router.currentRoute.value.path).toBe(EDIT_A)
    expect(valueOf(page, 'body')).toBe('書きかけ')

    external.confirm.mockClear()
    await type(page, 'body', '本文')
    await click(page, 'blog-duplicate-button')
    expect(confirmTexts()).toEqual([])
    expect(router.currentRoute.value.path).toBe(EDIT_B)
  })

  it('CMP-261231-0025 AC-10: query だけの変更では、未保存の入力があっても確認が出ず入力も残る', async () => {
    const { page, router } = await open()
    await type(page, 'title', '書きかけ')
    await router.push(`${EDIT_A}?tab=preview`)
    await settle()
    expect(confirmTexts()).toEqual([])
    expect(router.currentRoute.value.query.tab).toBe('preview')
    expect(valueOf(page, 'title')).toBe('書きかけ')
    await expectUnsavedGuard(router, 'query の変更後の離脱')
  })
})

describe('AC-11 操作の成功後の自動遷移', () => {
  const PUBLISHES = [
    { name: '公開', status: 'DRAFT', button: 'blog-publish-now-button' },
    { name: '再公開', status: 'UNPUBLISHED', button: 'blog-republish-button' },
  ]
  it.each(PUBLISHES)('CMP-261231-0025 AC-11: 未保存の入力は$name の前に保存され、成功後の遷移では出ない', async ({ status, button }) => {
    posts[A]!.status = status
    const { page, router } = await open()
    await type(page, 'body', '公開する内容')
    await expectUnsavedGuard(router, '公開前')
    external.confirm.mockClear()
    await click(page, button)
    expect(countOf('publish')).toBe(1)
    expect(posts[A]!.body).toBe('公開する内容')
    expect(confirmTexts()).toEqual([])
    expect(router.currentRoute.value.path).toBe('/teams/tokyo/blog')
  })

  it.each(PUBLISHES)('CMP-261231-0025 AC-11: $name の通信中に新しく入力したら、成功後の遷移で未保存の確認が出る', async ({ status, button }) => {
    posts[A]!.status = status
    const { page, router } = await open()
    const held = hold('publish')
    await click(page, button)
    expect(countOf('publish')).toBe(1)
    await type(page, 'body', '公開後の追記')
    await held.release()
    expect(confirmTexts()).toEqual([UNSAVED_TEXT])
    expect(router.currentRoute.value.path).toBe(EDIT_A)
    expect(valueOf(page, 'body')).toBe('公開後の追記')
  })

  it('CMP-261231-0025 AC-11: セルフレビューの削除は、失敗なら出続け、成功すれば未保存があっても離脱の確認は出ない', async () => {
    Object.assign(posts[A]!, { personal: true, status: 'PENDING_SELF_REVIEW' })
    const { page, router } = await open()
    const deleteLabel = jaText('blog_pages', 'blog_pages.edit.delete')!
    await type(page, 'body', '消す記事の書きかけ')
    await changeVisibility(page, 'PRIVATE')

    external.confirm.mockReturnValue(true)
    failNext('review', httpError(500))
    await clickLabel(page, deleteLabel)
    expect(countOf('review')).toBe(1)
    await expectUnsavedGuard(router, '削除の失敗後')

    external.confirm.mockClear()
    // 削除の確認だけ承諾する。離脱の確認が出れば取り消しになり、遷移しない
    external.confirm.mockImplementation(message => message === DELETE_TEXT)
    await clickLabel(page, deleteLabel)
    expect(countOf('review')).toBe(2)
    expect(confirmTexts()).toEqual([DELETE_TEXT])
    expect(router.currentRoute.value.path).toBe('/dashboard')
  })
})

describe('AC-12 公開中の記事', () => {
  it.each(['PUBLISHED', 'ARCHIVED'])('CMP-261231-0025 AC-12: %s の記事でも、未保存なら出て、保存すれば出ない', async (status) => {
    posts[A]!.status = status
    const { page, router } = await open()
    expectNoWarning('開いただけ')
    for (const field of ['title', 'body'] as const) {
      const original = valueOf(page, field)
      await type(page, field, '書きかけ')
      await expectUnsavedGuard(router, `${field} の入力後`)
      expect(valueOf(page, field)).toBe('書きかけ')
      await type(page, field, original)
    }
    await type(page, 'body', '直した本文')
    await tickAutoSave() // 公開中は自動保存を送らない
    expect(countOf('autoSave')).toBe(0)
    await expectUnsavedGuard(router, '自動保存の時刻の後')
    await pressSave(page)
    await expectLeavesFreely(router, '保存の後')
  })
})

describe('AC-13 読込中・読込失敗・離れた後', () => {
  it('CMP-261231-0025 AC-13: 読込中と読込失敗の画面では出ない（読み込めた画面では出る）', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined)
    const held = hold('load')
    // title の query は読込前の題名の初期値になる
    const { page, router } = await open(`${EDIT_A}?title=${encodeURIComponent('仮の題')}`)
    expectNoWarning('読込中')
    await held.fail(httpError(500))
    expect(page.find('[data-testid="blog-load-error"]').exists()).toBe(true)
    await expectLeavesFreely(router, '読込失敗')

    await router.push(EDIT_A)
    await settle()
    await type(page, 'title', '書きかけ')
    await expectUnsavedGuard(router, '読み込めた画面の入力後')
  })

  it('CMP-261231-0025 AC-13: 未保存のまま読み込み直して失敗したら、入力欄が無いので出ない', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined)
    const { page, router } = await open()
    posts[A]!.version = 5
    await type(page, 'title', '書きかけ')
    await pressSave(page)
    await expectUnsavedGuard(router, '競合')
    external.confirm.mockClear()
    external.confirm.mockReturnValue(true)
    failNext('load', httpError(500))
    await page.find('[data-testid="blog-version-conflict"]').find('button').trigger('click')
    await settle()
    expect(confirmTexts()).toEqual([RELOAD_TEXT])
    expect(page.find('[data-testid="blog-load-error"]').exists()).toBe(true)
    await expectLeavesFreely(router, '読込失敗')
  })

  it('CMP-261231-0025 AC-13: 未保存のまま承諾して離れた後に、beforeunload のリスナーが残らない', async () => {
    const live = new Set<unknown>()
    const add = window.addEventListener.bind(window)
    const remove = window.removeEventListener.bind(window)
    vi.spyOn(window, 'addEventListener').mockImplementation((...args: Parameters<typeof add>) => {
      if (String(args[0]) === 'beforeunload') live.add(args[1])
      add(...args)
    })
    vi.spyOn(window, 'removeEventListener').mockImplementation((...args: Parameters<typeof remove>) => {
      if (String(args[0]) === 'beforeunload') live.delete(args[1])
      remove(...args)
    })
    const { page, router } = await open()
    await type(page, 'title', '書きかけ')
    expect(live.size, '編集中はリスナーがある').toBeGreaterThan(0)
    await expectUnsavedGuard(router, '編集中')
    external.confirm.mockReturnValue(true)
    await router.push('/other')
    await settle()
    expect(router.currentRoute.value.path).toBe('/other')
    expectNoWarning('離れた後')
    expect(live.size, '離れた後はリスナーが無い').toBe(0)
  })
})

describe('検分1 ログアウト・セッション失効の後', () => {
  it('CMP-261231-0025 検分1: 未ログインの間は自動保存を送らず、未保存の入力の確認は残る', async () => {
    const { page, router } = await open()
    await type(page, 'body', '書きかけ')
    external.auth!.currentUser = null
    await tickAutoSave()
    await tickAutoSave()
    expect(countOf('autoSave')).toBe(0)
    await expectUnsavedGuard(router, '失効後')
    expect(valueOf(page, 'body')).toBe('書きかけ')

    external.auth!.currentUser = { id: 1 }
    await tickAutoSave()
    expect(countOf('autoSave')).toBe(1)
  })

  it('CMP-261231-0025 検分1: 未ログインなら、送信中・アップロード中だけでは確認を出さない', async () => {
    const { page, router } = await open()
    const issue = hold('issue')
    await click(page, 'blog-preview-issue')
    external.uploadImage.mockReturnValueOnce(new Promise(() => undefined))
    await selectFile(page, 'image/*', new File(['x'], 'p.png', { type: 'image/png' }))
    await expectPendingGuard(router, 'ログイン中')
    external.auth!.currentUser = null
    await settle()
    await expectLeavesFreely(router, '失効後')
    await issue.release()
  })
})

describe('検分2 公開後のお知らせ登録', () => {
  it.each(['成功', '失敗'])('CMP-261231-0025 検分2: お知らせ登録の応答待ち中は送信中の確認が出て、%sの後の自動遷移では出ない', async (outcome) => {
    const { page, router } = await open()
    page.findComponent({ name: 'AnnouncementToggle' }).vm.$emit('update:modelValue', true)
    await settle()
    const held = hold('announce')
    await click(page, 'blog-publish-now-button')
    expect(countOf('announce')).toBe(1)
    await expectPendingGuard(router, '登録の応答待ち')

    external.confirm.mockClear()
    if (outcome === '成功') await held.release()
    else await held.fail(httpError(500))
    expect(confirmTexts()).toEqual([])
    expect(router.currentRoute.value.path).toBe('/teams/tokyo/blog')
  })
})

describe('検分3 公開範囲は最後に読み込んだ・保存できた値と比べる', () => {
  beforeEach(() => {
    posts[A]!.personal = true
  })

  it('CMP-261231-0025 検分3: 変えてから元の値へ戻したら出ない', async () => {
    const { page, router } = await open()
    await changeVisibility(page, 'PRIVATE')
    await expectUnsavedGuard(router, '変更後')
    await changeVisibility(page, 'PUBLIC')
    await expectLeavesFreely(router, '元に戻した後')
  })

  it.each([
    { label: '元の値へ戻した', later: 'PUBLIC' },
    { label: '別の値へ変えた', later: 'FOLLOWERS_ONLY' },
  ])('CMP-261231-0025 検分3: PUT の応答待ち中に$label場合は出て、送った値にすると出ない', async ({ later }) => {
    const { page, router } = await open()
    await changeVisibility(page, 'PRIVATE')
    const held = hold('put')
    await pressSave(page)
    expect(countOf('put')).toBe(1)
    await changeVisibility(page, later)
    await expectGuarded(router, '応答前')
    await held.release()
    await expectUnsavedGuard(router, '応答後')
    await changeVisibility(page, 'PRIVATE')
    await expectLeavesFreely(router, '送った値')
  })

  it('CMP-261231-0025 検分3: 公開範囲だけ変えて PUT が失敗したら出続け、元の値へ戻すと出ない', async () => {
    const { page, router } = await open()
    await changeVisibility(page, 'PRIVATE')
    failNext('put', httpError(500))
    await pressSave(page)
    expect(countOf('put')).toBe(1)
    await expectUnsavedGuard(router, '失敗後')
    await changeVisibility(page, 'PUBLIC')
    await expectLeavesFreely(router, '元に戻した後')
  })
})

describe('検分5 読込中のページ内遷移', () => {
  it('CMP-261231-0025 検分5: 読込中は確認なしで別ページへ遷移できる', async () => {
    const held = hold('load')
    const { router } = await open(`${EDIT_A}?title=${encodeURIComponent('仮の題')}`)
    await expectLeavesFreely(router, '読込中')
    await held.release()
  })
})

describe('ログアウトの前の確認との連携（本物の部品）', () => {
  it('CMP-261231-0025: 承諾した後は、ログアウトの遷移で離脱の確認が重ならない', async () => {
    const { page, router } = await open()
    await type(page, 'body', '書きかけ')
    external.confirm.mockReturnValue(true)
    expect(confirmUnsavedBeforeLogout()).toBe(true)
    external.auth!.currentUser = null
    await settle()
    expectNoWarning('承諾後')
    await router.push('/other')
    await settle()
    expect(confirmTexts()).toEqual([UNSAVED_TEXT])
    expect(router.currentRoute.value.path).toBe('/other')
  })

  it('CMP-261231-0025: 取り消した後は、入力が残り「保存」が送れる', async () => {
    const { page } = await open()
    await type(page, 'body', '書きかけ')
    external.confirm.mockReturnValue(false)
    expect(confirmUnsavedBeforeLogout()).toBe(false)
    await pressSave(page)
    expect(countOf('put')).toBe(1)
  })
})

describe('セッションが切れた後の保存', () => {
  const SESSION_ENDED = jaText('common', 'blog.post.sessionEnded')

  it('CMP-261231-0025: 保存を押しても PUT を送らず、ログインし直す案内を出す', async () => {
    const { page } = await open()
    await type(page, 'body', '書きかけ')
    external.auth!.currentUser = null
    await pressSave(page)
    expect(countOf('put')).toBe(0)
    expect(SESSION_ENDED).toBeTruthy()
    expect(external.error.mock.calls.map(c => c[0])).toEqual([SESSION_ENDED])
    expect(valueOf(page, 'body')).toBe('書きかけ')
  })

  it('CMP-261231-0025: 公開を押しても PUT も公開も送らない', async () => {
    const { page } = await open()
    await type(page, 'body', '書きかけ')
    external.auth!.currentUser = null
    await click(page, 'blog-publish-now-button')
    expect(countOf('put')).toBe(0)
    expect(countOf('publish')).toBe(0)
    expect(external.error.mock.calls.map(c => c[0])).toEqual([SESSION_ENDED])
  })

  it('CMP-261231-0025: 保存が 401 で失敗して切れた場合も、「しばらくしてから」の案内を出さない', async () => {
    const { page } = await open()
    await type(page, 'body', '書きかけ')
    const put = hold('put')
    await pressSave(page)
    external.auth!.currentUser = null
    await put.fail(httpError(401))
    expect(external.error.mock.calls.map(c => c[0])).toEqual([SESSION_ENDED])
    expect(page.text()).toContain(SESSION_ENDED)
    expect(page.text()).not.toContain(jaText('common', 'blog.post.saveInvalid'))
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('CMP-261231-0025: %s に blog.post.sessionEnded がある', (locale) => {
    const raw = readFileSync(resolve(process.cwd(), `app/locales/${locale}/common.json`), 'utf-8').replace(/^\uFEFF/, '')
    expect((JSON.parse(raw) as { blog: { post: Record<string, string> } }).blog.post.sessionEnded?.trim()).toBeTruthy()
  })
})
