// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { computed, onMounted, ref, shallowRef, watch, type Component } from 'vue'
import Avatar from 'primevue/avatar'
import SectionCard from '../SectionCard.vue'
import BulletinThreadDetail from './BulletinThreadDetail.vue'
import BulletinThreadList from './BulletinThreadList.vue'
import BulletinArchiveView from './BulletinArchiveView.vue'
import type { BulletinThreadResponse } from '~/types/bulletin'
import { sanitizeHtml } from '~/utils/sanitizeHtml'

const mocks = vi.hoisted(() => ({
  getThread: vi.fn(), getReplies: vi.fn(), listThreadAttachments: vi.fn(), markRead: vi.fn(),
  getThreads: vi.fn(), getCategories: vi.fn(), getArchiveThreads: vi.fn(), getArchiveFolderTree: vi.fn(),
  showError: vi.fn(), showSuccess: vi.fn(), createReply: vi.fn(), deleteThread: vi.fn(), confirmRequire: vi.fn(),
  deleteAttachment: vi.fn(),
}))
vi.mock('~/composables/useBulletinApi', () => ({ useBulletinApi: () => mocks }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ showError: mocks.showError, showSuccess: mocks.showSuccess }) }))
vi.mock('~/composables/useRelativeTime', () => ({ useRelativeTime: () => ({ relativeTime: () => '先ほど' }) }))
vi.mock('~/composables/useUndoToast', () => ({ useUndoToast: () => ({ showUndoToast: vi.fn() }) }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => ({ currentUser: { id: 1 } }) }))
vi.mock('primevue/useconfirm', () => ({ useConfirm: () => ({ require: mocks.confirmRequire }) }))
vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key === 'bulletin.unknownAuthor' ? '投稿者不明' : key }) }))

// import した辞書はコンパイル済みの形になるため、JSON の原文を読む。
const jaBulletin: unknown = JSON.parse(readFileSync(resolve(process.cwd(), 'app/locales/ja/bulletin.json'), 'utf-8').replace(/^\uFEFF/, ''))

/** テンプレートの $t は本番の ja 辞書で引く（画面に出る日本語で照合するため）。 */
function ja(key: string, params: Record<string, unknown> = {}): string {
  const found = key.split('.').reduce<unknown>((node, part) => (node as Record<string, unknown> | undefined)?.[part], jaBulletin)
  return typeof found === 'string' ? found.replace(/\{(\w+)\}/g, (_, name: string) => String(params[name])) : key
}

function thread(displayName: string | null = null, body = '<p>消えてはならない本文</p>'): BulletinThreadResponse {
  return {
    id: 163, categoryId: null, categoryName: null, categoryColor: null,
    scopeType: 'TEAM', scopeId: '1', author: { id: displayName === null ? null : 1, displayName, avatarUrl: null },
    title: 'アンケートの題名', body, priority: 'INFO', readTrackingMode: 'NONE',
    isPinned: false, isLocked: false, isArchived: false, replyCount: 0, readCount: 0,
    isRead: false, reactionSummary: {}, myReactions: [], lastRepliedAt: null,
    createdAt: '2026-10-18T22:00:00', updatedAt: '2026-10-18T22:00:00',
  }
}

const stubs = {
  SectionCard, Avatar,
  Button: { name: 'Button', props: ['label', 'disabled', 'loading'], emits: ['click'], template: '<button :disabled="disabled || loading" @click="$emit(\'click\')">{{ label }}</button>' },
  Textarea: { props: ['modelValue'], emits: ['update:modelValue'], template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' },
  LoadingBounce: true,
  InputText: true, Select: true, Paginator: true, DashboardEmptyState: true,
  BulletinArchiveFolderTree: true, BulletinArchiveFolderEditDialog: true, Dialog: true,
}

beforeEach(() => {
  vi.clearAllMocks()
  // Nuxt起動を伴わないhappy-dom実行でも、Vueと製品サニタイズは実物を使う。
  for (const [name, value] of Object.entries({ computed, onMounted, ref, shallowRef, watch, sanitizeHtml })) {
    vi.stubGlobal(name, value)
  }
  vi.stubGlobal('useBulletinApi', () => mocks)
  vi.stubGlobal('useNotification', () => ({ showError: mocks.showError, showSuccess: mocks.showSuccess }))
  vi.stubGlobal('useRelativeTime', () => ({ relativeTime: () => '先ほど' }))
  vi.stubGlobal('useUndoToast', () => ({ showUndoToast: vi.fn() }))
  vi.stubGlobal('useAuthStore', () => ({ currentUser: { id: 1 } }))
  vi.stubGlobal('useConfirm', () => ({ require: mocks.confirmRequire }))
  vi.stubGlobal('useI18n', () => ({ t: (key: string) => key === 'bulletin.unknownAuthor' ? '投稿者不明' : key }))
  mocks.getThread.mockResolvedValue({ data: thread() })
  mocks.getReplies.mockResolvedValue({ data: [] })
  mocks.listThreadAttachments.mockResolvedValue([])
  mocks.markRead.mockResolvedValue({})
  mocks.getCategories.mockResolvedValue({ data: [] })
  mocks.getThreads.mockResolvedValue({ data: [], meta: { page: 0, totalPages: 0 } })
  mocks.getArchiveThreads.mockResolvedValue({ data: [], meta: { page: 0, totalPages: 0 } })
  mocks.getArchiveFolderTree.mockResolvedValue({ data: [], meta: { unfiledThreadCount: 0 } })
})
afterEach(() => vi.unstubAllGlobals())

function renderDetail() {
  const errors: unknown[] = []
  const view = mount(BulletinThreadDetail, {
    props: { threadId: 163, canManage: true },
    global: { mocks: { $t: ja }, stubs, config: { errorHandler: error => errors.push(error) } },
  })
  return { view, errors }
}

describe('掲示板詳細の投稿者表示', () => {
  it('AC1: 投稿者の全fieldがnullでも題名・本文・代替名・Avatarを描画する', async () => {
    const { view, errors } = renderDetail()
    await flushPromises()

    expect(view.find('h2').exists()).toBe(true)
    expect(view.find('h2').text()).toBe('アンケートの題名')
    expect(view.find('.article-body').text()).toBe('消えてはならない本文')
    expect(view.text()).toContain('投稿者不明')
    expect(view.findComponent(Avatar).props('label')).toBe('投')
    expect(errors).toEqual([])
  })

  it('AC2: SURVEY由来の空本文・返信0件・添付0件でも題名を描画する', async () => {
    mocks.getThread.mockResolvedValue({ data: thread(null, '') })
    const { view, errors } = renderDetail()
    await flushPromises()

    expect(view.find('h2').text()).toBe('アンケートの題名')
    expect(view.find('.article-body').text()).toBe('')
    expect(view.text()).toContain('返信 0件')
    expect(errors).toEqual([])
  })

  it.each([
    ['', '投稿者不明', '投'],
    ['山', '山', '山'],
    ['山田太郎', '山田太郎', '山'],
  ])('AC3: 表示名「%s」を「%s」・頭文字「%s」で描画する', async (name, expected, initial) => {
    mocks.getThread.mockResolvedValue({ data: thread(name) })
    const { view, errors } = renderDetail()
    await flushPromises()

    expect(view.text()).toContain(expected)
    expect(view.findComponent(Avatar).props('label')).toBe(initial)
    expect(errors).toEqual([])
  })

  it('AC4: threadId切替でnull投稿者から通常投稿者へ再取得・表示する', async () => {
    const { view, errors } = renderDetail()
    await flushPromises()
    expect(view.text()).toContain('投稿者不明')
    mocks.getThread.mockResolvedValue({ data: { ...thread('佐藤花子'), id: 164, title: '次の題名' } })

    await view.setProps({ threadId: 164 })
    await flushPromises()

    expect(mocks.getThread).toHaveBeenLastCalledWith(164)
    expect(view.find('h2').text()).toBe('次の題名')
    expect(view.text()).toContain('佐藤花子')
    expect(view.text()).not.toContain('投稿者不明')
    expect(view.findComponent(Avatar).props('label')).toBe('佐')
    expect(errors).toEqual([])
  })

  it('AC6: 初回getThreadが403なら本文と管理操作を描画しない', async () => {
    mocks.getThread.mockRejectedValue({ statusCode: 403 })
    const { view, errors } = renderDetail()
    await flushPromises()

    expect(view.find('h2').exists()).toBe(false)
    expect(view.find('.article-body').exists()).toBe(false)
    expect(view.findAllComponents({ name: 'Button' })).toHaveLength(0)
    expect(mocks.markRead).not.toHaveBeenCalled()
    expect(mocks.showError).toHaveBeenCalledOnce()
    expect(errors).toEqual([])
  })
})

const threadListCases: Array<[string, Component, typeof mocks.getThreads]> = [
  ['一覧', BulletinThreadList, mocks.getThreads],
  ['保管庫', BulletinArchiveView, mocks.getArchiveThreads],
]

describe.each(threadListCases)('掲示板%sの投稿者表示', (_name, component, getThreads) => {
  it.each([null, '', '山田太郎'])('AC5: 投稿者名%sを代替名または通常名で描画する', async (name) => {
    getThreads.mockResolvedValue({ data: [thread(name)], meta: { page: 0, totalPages: 1 } })
    const view = mount(component, {
      props: { scopeType: 'TEAM', scopeId: '1', canManage: false },
      global: { stubs, mocks: { $t: (key: string) => key } },
    })
    await flushPromises()

    expect(view.find('h3').text()).toBe('アンケートの題名')
    expect(view.text()).toContain(name || '投稿者不明')
  })
})

const reply = { id: 1, threadId: 163, parentId: null, authorId: 1,
  author: { id: 1, displayName: '返信者', avatarUrl: null }, body: '親返信', depth: 0,
  isEdited: false, replyCount: 0, children: [], createdAt: '2026-10-24T12:00:00+09:00', updatedAt: '2026-10-24T12:00:00+09:00' }

describe('受信した子返信と投稿結果を表示する', () => {
  it('親返信と受信した子返信の名前と本文を表示する', async () => {
    mocks.getReplies.mockResolvedValue({ data: [{ ...reply, children: [{ ...reply, id: 2, parentId: 1, depth: 1, body: '子返信', author: { displayName: '子返信者' } }] }] })
    const { view, errors } = renderDetail()
    await flushPromises()
    expect(view.text()).toContain('親返信')
    expect(view.text()).toContain('子返信者')
    expect(view.text()).toContain('子返信')
    expect(errors).toEqual([])
  })
  it('返信直後も名前と本文を表示し成功時だけ入力を消す', async () => {
    mocks.createReply.mockResolvedValue({ data: { ...reply, body: '直後の返信' } })
    const { view, errors } = renderDetail()
    await flushPromises()
    await view.get('textarea').setValue('直後の返信')
    await view.findAll('button').find(button => button.text() === '返信')!.trigger('click')
    await flushPromises()
    expect(view.text()).toContain('直後の返信')
    expect(view.text()).toContain('返信者')
    expect(view.get('textarea').element.value).toBe('')
    expect(errors).toEqual([])
  })
  it('返信失敗時は入力を保持する', async () => {
    mocks.createReply.mockRejectedValue(new Error('offline'))
    const { view } = renderDetail()
    await flushPromises()
    await view.get('textarea').setValue('再送する本文')
    await view.findAll('button').find(button => button.text() === '返信')!.trigger('click')
    await flushPromises()
    expect(view.get('textarea').element.value).toBe('再送する本文')
  })
})

/**
 * CMP-261118-0900（設計書 F08.7.1 01_communication.md §10.5）:
 * 参加者画面の VIEW 利用者には返信欄を出さない（canReply、既定 true）。
 * 未ロックのスレッドで canReply=false のとき「ロックされています」と誤表示しない（v-else → v-else-if）。
 * canManage は渡さない（参加者画面と同じ条件。管理ボタンのロックアイコンと混同しないため）。
 */
describe('返信可否（canReply）とロック表示', () => {
  function renderWithReply(isLocked: boolean, canReply?: boolean) {
    mocks.getThread.mockResolvedValue({ data: { ...thread('山田太郎'), isLocked } })
    const errors: unknown[] = []
    const props: Record<string, unknown> = { threadId: 163 }
    if (canReply !== undefined) props.canReply = canReply
    const view = mount(BulletinThreadDetail, {
      props: props as { threadId: number },
      global: { mocks: { $t: ja }, stubs, config: { errorHandler: error => errors.push(error) } },
    })
    return { view, errors }
  }
  function replyFormShown(view: ReturnType<typeof mount>) {
    return view.find('textarea').exists() || view.findAll('button').some(b => b.text() === '返信')
  }
  function lockNoticeShown(view: ReturnType<typeof mount>) {
    return view.find('i.pi-lock').exists() || view.text().includes('ロックされています')
  }

  it('AC-P25: canReply=false・未ロックでは返信欄もロック表示も出さない（VIEW）', async () => {
    const { view, errors } = renderWithReply(false, false)
    await flushPromises()
    expect(view.find('h2').text()).toBe('アンケートの題名')
    expect(replyFormShown(view)).toBe(false)
    expect(lockNoticeShown(view)).toBe(false)
    expect(errors).toEqual([])
  })

  it('AC-P25: canReply=false・ロック済みでは返信欄を出さずロック表示を出す（VIEW）', async () => {
    const { view, errors } = renderWithReply(true, false)
    await flushPromises()
    expect(replyFormShown(view)).toBe(false)
    expect(lockNoticeShown(view)).toBe(true)
    expect(errors).toEqual([])
  })

  it('AC-P25: canReply=true・未ロックでは返信欄を出しロック表示を出さない（POST）', async () => {
    const { view, errors } = renderWithReply(false, true)
    await flushPromises()
    expect(view.find('textarea').exists()).toBe(true)
    expect(lockNoticeShown(view)).toBe(false)
    expect(errors).toEqual([])
  })

  it('AC-P25: canReply=true・ロック済みでは返信欄を出さずロック表示を出す（POST）', async () => {
    const { view, errors } = renderWithReply(true, true)
    await flushPromises()
    expect(replyFormShown(view)).toBe(false)
    expect(lockNoticeShown(view)).toBe(true)
    expect(errors).toEqual([])
  })

  it('AC-P31: canReply 未指定（既存の呼び出し元）は従来どおり返信欄を出し、返信できる', async () => {
    mocks.createReply.mockResolvedValue({ data: { ...reply, body: '既定で返信できる' } })
    const { view, errors } = renderWithReply(false)
    await flushPromises()
    expect(view.find('textarea').exists()).toBe(true)
    expect(lockNoticeShown(view)).toBe(false)
    await view.get('textarea').setValue('既定で返信できる')
    await view.findAll('button').find(button => button.text() === '返信')!.trigger('click')
    await flushPromises()
    expect(mocks.createReply).toHaveBeenCalledWith(163, '既定で返信できる')
    expect(errors).toEqual([])
  })

  it('AC-P31: canReply 未指定・ロック済みは従来どおりロック表示を出す', async () => {
    const { view } = renderWithReply(true)
    await flushPromises()
    expect(replyFormShown(view)).toBe(false)
    expect(lockNoticeShown(view)).toBe(true)
  })
})

describe('添付の削除ボタンは本人性と管理権限を分けて判定する（CMP-261216-0922 AC-24）', () => {
  const files = [1, 2].map(createdBy => ({
    id: createdBy, targetType: 'THREAD', targetId: 163, originalFilename: `file-${createdBy}`, fileSize: 1, createdBy,
  }))
  async function deleteButtons(props: { canManage: boolean, canDeleteOthersAttachments?: boolean }, scopeType: string) {
    mocks.getThread.mockResolvedValue({ data: { ...thread(), scopeType } })
    mocks.listThreadAttachments.mockResolvedValue(files)
    const view = mount(BulletinThreadDetail, {
      props: { threadId: 163, ...props },
      global: { stubs, mocks: { $t: (key: string) => key } },
    })
    await flushPromises()
    return view.findAll('button').filter(button => button.text() === 'bulletin.attachment.delete').length
  }

  it.each(['TEAM', 'ORGANIZATION'])('%s: 他人の添付は canDeleteOthersAttachments のときだけ、本人の添付は常に出す', async (scopeType) => {
    expect(await deleteButtons({ canManage: true, canDeleteOthersAttachments: false }, scopeType)).toBe(1)
    expect(await deleteButtons({ canManage: true, canDeleteOthersAttachments: true }, scopeType)).toBe(2)
    expect(await deleteButtons({ canManage: false }, scopeType)).toBe(1)
  })

  it('TEAM で専用の指定が無ければ、管理者表示でも他人の添付の削除は出さない', async () => {
    expect(await deleteButtons({ canManage: true }, 'TEAM')).toBe(1)
  })

  it.each(['VILLAGE', 'TOURNAMENT', 'TOURNAMENT_DIVISION', 'PERSONAL'])('%s は従来どおり canManage で出す', async (scopeType) => {
    expect(await deleteButtons({ canManage: true }, scopeType)).toBe(2)
    expect(await deleteButtons({ canManage: false }, scopeType)).toBe(1)
  })
})

/**
 * スレッドの管理ボタンの出し分け（CMP-261216-0922）。BE（BulletinThreadService#deleteThread）は、
 * 本人のスレッド削除を権限なしで許し、他人のスレッド削除・ピン・ロックは requireManageContent（ADMIN か
 * MANAGE_CONTENT を明示付与された DEPUTY）で判定する。canManage はその資格を親画面が渡す。
 * VILLAGE・TOURNAMENT・PERSONAL は従来どおり canManage だけで出す。
 */
describe('掲示板詳細の管理ボタンの出し分け', () => {
  const labels = (view: ReturnType<typeof mount>) => view.findAll('button').map(button => button.text())

  it.each([
    { who: '本人（管理の資格なし）', scopeType: 'TEAM', authorId: 1, canManage: false, del: true, pinLock: false },
    { who: '本人（管理の資格なし）', scopeType: 'ORGANIZATION', authorId: 1, canManage: false, del: true, pinLock: false },
    { who: '他人（管理の資格なし: MEMBER・付与なし DEPUTY）', scopeType: 'TEAM', authorId: 2, canManage: false, del: false, pinLock: false },
    { who: '他人（管理の資格あり: ADMIN・付与あり DEPUTY）', scopeType: 'TEAM', authorId: 2, canManage: true, del: true, pinLock: true },
    { who: '本人（管理の資格あり）', scopeType: 'ORGANIZATION', authorId: 1, canManage: true, del: true, pinLock: true },
    { who: '村の本人（管理の資格なし・従来どおり出さない）', scopeType: 'VILLAGE', authorId: 1, canManage: false, del: false, pinLock: false },
  ] as const)('$scopeType の $who → 削除 $del・ピン/ロック $pinLock', async ({ scopeType, authorId, canManage, del, pinLock }) => {
    mocks.getThread.mockResolvedValue({ data: { ...thread('投稿者'), scopeType, author: { id: authorId, displayName: '投稿者', avatarUrl: null } } })
    const view = mount(BulletinThreadDetail, { props: { threadId: 163, canManage }, global: { mocks: { $t: ja }, stubs } })
    await flushPromises()
    expect(labels(view).includes('削除')).toBe(del)
    expect(labels(view).includes('ピン留め')).toBe(pinLock)
    expect(labels(view).includes('ロック')).toBe(pinLock)
  })
})

/** スレッドの削除は取り消せないので確認を通す（CMP-261216-0922。本人にも削除ボタンを出すようにしたため）。 */
describe('掲示板詳細のスレッド削除の確認', () => {
  it.each(['TEAM', 'ORGANIZATION'] as const)('%s: キャンセルでは削除を送らず、承認で送る', async (scopeType) => {
    const confirmRequire = mocks.confirmRequire
    mocks.deleteThread.mockResolvedValue({})
    mocks.getThread.mockResolvedValue({ data: { ...thread('投稿者'), scopeType, author: { id: 1, displayName: '投稿者', avatarUrl: null } } })
    const view = mount(BulletinThreadDetail, { props: { threadId: 163, canManage: false }, global: { mocks: { $t: ja }, stubs } })
    await flushPromises()
    const deleteButton = () => view.findAll('button').find(button => button.text() === '削除')!

    await deleteButton().trigger('click')
    await flushPromises()
    expect(confirmRequire).toHaveBeenCalledTimes(1)
    expect(mocks.deleteThread).not.toHaveBeenCalled()
    const first = confirmRequire.mock.calls[0]![0] as { header: string, message: string, reject?: () => void, accept: () => Promise<void> | void }
    expect(first.header).toBe('bulletin.thread.deleteConfirmHeader')
    expect(first.message).toBe('bulletin.thread.deleteConfirmMessage')
    first.reject?.()
    await flushPromises()
    expect(mocks.deleteThread).not.toHaveBeenCalled()

    await deleteButton().trigger('click')
    await flushPromises()
    await (confirmRequire.mock.calls[1]![0] as { accept: () => Promise<void> | void }).accept()
    await flushPromises()
    expect(mocks.deleteThread).toHaveBeenCalledWith(163)
    expect(view.emitted('back')).toHaveLength(1)
  })
})

/**
 * 削除の連打（CMP-261230-0440 AC-10）。確認ダイアログは閉じるアニメーション中も承諾を押せるので、
 * 承諾が何度届いても DELETE は1回、成功後に失敗の通知を出さない。
 */
describe('掲示板詳細の削除の連打', () => {
  type Confirm = { accept: () => Promise<void> | void, reject?: () => void }
  const confirmAt = (index: number) => mocks.confirmRequire.mock.calls[index]![0] as Confirm
  const alreadyDeleted = () => Promise.reject(Object.assign(new Error('not found'), { statusCode: 404 }))

  async function openDetail() {
    const rendered = renderDetail()
    await flushPromises()
    const press = async () => {
      await rendered.view.findAll('button').find(button => button.text() === '削除')!.trigger('click')
    }
    return { ...rendered, press }
  }

  it('AC-10: 承諾が5回届いても DELETE は1回で、失敗の通知を出さない', async () => {
    mocks.deleteThread.mockResolvedValueOnce({}).mockImplementation(alreadyDeleted)
    const { view, press } = await openDetail()
    await press()
    for (let i = 0; i < 5; i++) void confirmAt(0).accept()
    await flushPromises()

    expect(mocks.deleteThread).toHaveBeenCalledTimes(1)
    expect(mocks.showError).not.toHaveBeenCalled()
    expect(view.emitted('back')).toHaveLength(1)
  })

  it('AC-10: 応答待ちと成功後のゴミ箱の押し直しでも DELETE は1回', async () => {
    let resolve!: (value: unknown) => void
    mocks.deleteThread
      .mockImplementationOnce(() => new Promise((done) => { resolve = done }))
      .mockImplementation(alreadyDeleted)
    const { press } = await openDetail()
    /** 押すたびに出る確認があれば承諾する（出さないのも可）。 */
    const pressAndAccept = async () => {
      const before = mocks.confirmRequire.mock.calls.length
      await press()
      if (mocks.confirmRequire.mock.calls.length > before) void confirmAt(before).accept()
      await flushPromises()
    }
    await pressAndAccept()
    await pressAndAccept()
    resolve({})
    await flushPromises()
    await pressAndAccept()

    expect(mocks.deleteThread).toHaveBeenCalledTimes(1)
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('AC-10: 削除に失敗したら、もう一度削除できる', async () => {
    mocks.deleteThread.mockRejectedValueOnce(new Error('500')).mockResolvedValue({})
    const { view, press } = await openDetail()
    await press()
    await confirmAt(0).accept()
    await flushPromises()
    await press()
    await confirmAt(1).accept()
    await flushPromises()

    expect(mocks.deleteThread).toHaveBeenCalledTimes(2)
    expect(mocks.showError).toHaveBeenCalledOnce()
    expect(view.emitted('back')).toHaveLength(1)
  })

  it('AC-10: 添付の削除成功後、描画が追いつく前の押し直しで DELETE を再送しない', async () => {
    mocks.listThreadAttachments.mockResolvedValue([
      { id: 5, originalFilename: 'a.pdf', fileSize: 1, createdBy: 1 },
    ])
    mocks.deleteAttachment.mockResolvedValueOnce(undefined).mockImplementation(alreadyDeleted)
    const { view } = await openDetail()
    const button = view.findAllComponents({ name: 'Button' })
      .filter(component => component.props('label') === '削除').at(-1)!
    button.vm.$emit('click')
    // DELETE の完了だけを待ち、再描画（ボタンが消える）前にもう一度クリックを届ける。
    await Promise.resolve()
    await Promise.resolve()
    button.vm.$emit('click')
    await flushPromises()

    expect(mocks.deleteAttachment).toHaveBeenCalledTimes(1)
    expect(mocks.showError).not.toHaveBeenCalled()
  })
})
