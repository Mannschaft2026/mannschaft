import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { Component } from 'vue'
import KbPageDetail from '~/components/kb/KbPageDetail.vue'
import KbPageForm from '~/components/kb/KbPageForm.vue'
import KbPageTree from '~/components/kb/KbPageTree.vue'

/**
 * ナレッジベース画面のうち、実機では出せない文言（作成・公開・アーカイブの成功、失敗の通知）を確かめる（CMP-260905-2214）。
 * 画面から到達できる操作と6言語の表示は実機 spec（cmp-260905-2214-kb-i18n.real.spec.ts）で確かめる。
 */
const { api, notice } = vi.hoisted(() => {
  const names = [
    'getPages', 'getPage', 'createPage', 'updatePage', 'deletePage', 'publishPage', 'archivePage', 'pinPage', 'unpinPage',
    'favoritePage', 'unfavoritePage', 'searchPages', 'getRecentPages', 'getPinnedPages', 'getFavoritePages',
    'getRevisions', 'restoreRevision',
  ] as const
  return {
    api: Object.fromEntries(names.map((n) => [n, vi.fn()])) as Record<(typeof names)[number], ReturnType<typeof vi.fn>>,
    notice: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() },
  }
})
mockNuxtImport('useKnowledgeBaseApi', () => () => api)
mockNuxtImport('useNotification', () => () => notice)
// 削除は確認を挟むので、確認ダイアログは「実行」を押したものとする
mockNuxtImport('useConfirmDialog', () => () => ({ confirmAction: (o: { onAccept: () => void }) => o.onAccept() }))

const AT = '2026-12-01T00:00:00'
const kbPage = {
  id: 1, scopeType: 'TEAM', scopeId: '1', parentId: null, path: '/a', depth: 0, title: '手順', slug: 'a', body: null as string | null,
  icon: null, accessLevel: 'ALL_MEMBERS', status: 'DRAFT', viewCount: 0, createdBy: 1, lastEditedBy: 1, version: 2,
  createdAt: AT, updatedAt: AT,
}
const Overlay = {
  props: ['visible', 'header'],
  template: '<div v-if="visible" role="dialog"><h2>{{ header }}</h2><slot /><slot name="footer" /></div>',
}
const scope = { scopeType: 'teams', scopeId: 'x' }
let wrapper: VueWrapper | undefined
async function mount(component: Component, props: Record<string, unknown> = {}) {
  wrapper = await mountSuspended(component, {
    props: { ...scope, ...props }, global: { stubs: { Dialog: Overlay, FavoriteToggleButton: true } },
  })
  await flushPromises()
}
async function openForm(props: Record<string, unknown> = {}) {
  await mount(KbPageForm, { ...props, visible: false })
  await wrapper!.setProps({ visible: true })
  await flushPromises()
}
async function click(label: string) {
  const found = wrapper!.findAll('button').filter((b) => b.text() === label)
  expect(found.length, label).toBe(1)
  await found[0]!.trigger('click')
  await flushPromises()
}
const text = () => wrapper!.text().replace(/\s+/g, ' ')
const failing = () => Promise.reject(new Error('x'))

beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})
beforeEach(() => {
  vi.resetAllMocks()
  api.getPages.mockResolvedValue({ data: [] })
  api.getPage.mockResolvedValue({ data: kbPage })
  api.getRevisions.mockResolvedValue({ data: [] })
})
afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('ページの一覧', () => {
  // 表示言語の切替は毎回、その言語のファイル一式の読み込みを伴う。混んだ環境では既定の5秒を超えるため、上限を延ばす
  it('ツリーと一覧の状態・公開範囲・タブを日本語で出し、表示言語の切替に追従する', async () => {
    const pages = [
      { ...kbPage, status: 'DRAFT' },
      { ...kbPage, id: 2, status: 'PUBLISHED', accessLevel: 'ADMIN_ONLY' },
      { ...kbPage, id: 3, status: 'ARCHIVED', accessLevel: 'CUSTOM' },
    ]
    api.getPages.mockResolvedValue({ data: pages })
    api.getRecentPages.mockResolvedValue({ data: pages })
    await mount(KbPageTree, { canManage: true })
    expect(text()).toMatch(/フィルタ▼ ?新規ページ ?ページツリー ?最近 ?ピン留め ?お気に入り ?手順 ?下書き.*手順 ?公開.*手順 ?アーカイブ/)
    await click('最近')
    expect(text()).toMatch(/下書き ?全員.*公開 ?管理者のみ.*アーカイブ ?カスタム/)
    await click('フィルタ▼')
    const { $i18n } = useNuxtApp()
    try {
      await $i18n.setLocale('en')
      await flushPromises()
      expect(text()).toMatch(/Filters ▲ ?New page.*Page tree ?Recent ?Pinned ?Favorites ?Draft ?Everyone.*Published ?Admins only.*Archived ?Custom/)
      expect(wrapper!.getComponent({ name: 'Select' }).props('options')).toContainEqual({ label: 'Published', value: 'PUBLISHED' })
    } finally {
      await $i18n.setLocale('ja')
    }
  }, 60_000)

  it('取得の失敗を知らせる', async () => {
    api.getPages.mockImplementation(failing)
    await mount(KbPageTree)
    expect(notice.error).toHaveBeenLastCalledWith('ページの取得に失敗しました')
    expect(wrapper!.find('[data-testid="load-error-state"]').exists()).toBe(true)
    expect(text()).not.toContain('ページがありません')
  })
})

describe('ページの詳細', () => {
  it('公開とアーカイブの成功と失敗を知らせる', async () => {
    api.publishPage.mockImplementationOnce(failing).mockResolvedValue({ data: { ...kbPage, status: 'PUBLISHED' } })
    api.archivePage.mockImplementationOnce(failing).mockResolvedValue({ data: { ...kbPage, status: 'ARCHIVED' } })
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    expect(text()).toContain('まだ内容がありません')
    await click('公開')
    expect(notice.error).toHaveBeenLastCalledWith('公開に失敗しました')
    await click('公開')
    expect(notice.success).toHaveBeenLastCalledWith('ページを公開しました')
    await click('アーカイブ')
    expect(notice.error).toHaveBeenLastCalledWith('アーカイブに失敗しました')
    await click('アーカイブ')
    expect(notice.success).toHaveBeenLastCalledWith('ページをアーカイブしました')
    expect(text()).toMatch(/アーカイブ ?全メンバー/)
  })

  it('削除・ピン留め・ブックマーク・履歴・復元の失敗を知らせる', async () => {
    for (const n of ['deletePage', 'pinPage', 'favoritePage', 'getRevisions', 'restoreRevision'] as const) api[n].mockImplementation(failing)
    await mount(KbPageDetail, { pageId: 1, canManage: true })
    await click('削除')
    expect(notice.error).toHaveBeenLastCalledWith('削除に失敗しました')
    await click('ピン留め')
    expect(notice.error).toHaveBeenLastCalledWith('操作に失敗しました')
    notice.error.mockClear()
    await click('ブックマーク')
    expect(notice.error).toHaveBeenLastCalledWith('操作に失敗しました')
    await click('履歴')
    expect(notice.error).toHaveBeenLastCalledWith('履歴の取得に失敗しました')
    expect(text()).toMatch(/更新履歴 ?履歴がありません/)
    await click('履歴')
    api.getRevisions.mockResolvedValue({ data: [{ id: 9, revisionNumber: 1, editorId: 1, changeSummary: null, createdAt: AT }] })
    await click('履歴')
    await click('復元')
    expect(notice.error).toHaveBeenLastCalledWith('復元に失敗しました')
  })

  it('ページの取得の失敗を知らせる', async () => {
    api.getPage.mockImplementation(failing)
    await mount(KbPageDetail, { pageId: 1 })
    expect(notice.error).toHaveBeenLastCalledWith('ページの取得に失敗しました')
  })
})

describe('作成と編集', () => {
  it('作成の成功と失敗を知らせる', async () => {
    api.createPage.mockImplementationOnce(failing)
    await openForm()
    expect(text()).toMatch(/新規ページ ?タイトル ?\* ?アイコン ?アクセスレベル ?全メンバー ?親ページ ?なし \(ルート\) ?本文 ?キャンセル ?作成/)
    await wrapper!.get('input[placeholder="ページのタイトル"]').setValue('手順')
    await click('作成')
    expect(notice.error).toHaveBeenLastCalledWith('作成に失敗しました')
    await click('作成')
    expect(notice.success).toHaveBeenLastCalledWith('ページを作成しました')
  })

  it('更新の失敗と、カスタムの注意書き', async () => {
    api.updatePage.mockImplementation(failing)
    await openForm({ editPage: { ...kbPage, accessLevel: 'CUSTOM' } })
    expect(text()).toContain('ページを編集')
    expect(text()).toContain('カスタムACLは現在準備中です。選択中は「管理者のみ」と同等の制限が適用されます。')
    await click('更新')
    expect(notice.error).toHaveBeenLastCalledWith('更新に失敗しました')
  })
})
