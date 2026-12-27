import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from './[id]/edit.vue'

// CMP-261008-1704 差し戻し: 編集画面から「公開範囲を変更 → 公開／公開申請」までの連携と、処理中の選択の無効化。

const h = vi.hoisted(() => ({
  getEditablePost: vi.fn(),
  getMyPostIdentity: vi.fn(),
  updateMyPost: vi.fn(),
  publishMyPost: vi.fn(),
  selfReviewPost: vi.fn(),
  autoSave: vi.fn(),
  patchPublicVisible: vi.fn(),
  order: [] as string[],
}))

mockNuxtImport('useBlogApi', () => () => h)
mockNuxtImport('useRoute', () => () => ({ params: { id: '7' }, query: {} }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 1 } }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), info: vi.fn(), error: vi.fn() }))
mockNuxtImport('useBlogDuplicate', () => () => ({ duplicate: vi.fn(), duplicatingId: ref(null) }))
mockNuxtImport('navigateTo', () => vi.fn())

function post(status: string, identity: string | null = 'REAL_NAME', visibility = 'PUBLIC') {
  // 実 API の形: edit-source の応答に identity は無い。identity は GET /users/me/blog/posts/{id} だけが返す
  h.getMyPostIdentity.mockResolvedValue(identity === null ? { data: {} } : { data: { id: 7, identity } })
  return {
    data: {
      id: 7,
      content: { title: 'T', body: 'B', excerpt: null, coverImageUrl: null },
      meta: { status, visibility, publicVisible: true },
      scope: { authorId: 1 },
      audit: { version: 1 },
    },
  }
}

const stubs = {
  MarkdownEditor: true, BlogMediaUploader: true, BlogPreviewLinkPanel: true, PublicVisibleToggle: true,
  PageLoading: true, AnnouncementToggle: true, InputText: true, Message: true,
  Button: {
    props: ['label', 'loading', 'disabled'],
    emits: ['click'],
    template: '<button :disabled="disabled" v-bind="$attrs" @click="$emit(\'click\', $event)">{{ label }}</button>',
  },
  Select: {
    props: ['modelValue', 'options', 'optionLabel', 'optionValue', 'disabled'],
    emits: ['update:modelValue'],
    template: '<select :disabled="disabled" v-bind="$attrs" :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><option v-for="o in options" :key="o[optionValue]" :value="o[optionValue]">{{ o[optionLabel] }}</option></select>',
  },
}

async function mountPage() {
  const w = await mountSuspended(Page, { global: { stubs } })
  await flushPromises()
  return w
}

function buttonByText(w: Awaited<ReturnType<typeof mountPage>>, text: string) {
  const b = w.findAll('button').find(x => x.text() === text)
  if (!b) throw new Error(`button not found: ${text}`)
  return b
}

// 文言を日本語で確かめるため、表示言語を固定する
beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('編集画面の公開範囲の連携（CMP-261008-1704）', () => {
  beforeEach(() => {
    Object.values(h).forEach(f => typeof f === 'function' && 'mockReset' in f && (f as ReturnType<typeof vi.fn>).mockReset())
    h.order.length = 0
    h.updateMyPost.mockImplementation(async (_id: number, body: Record<string, unknown>) => {
      h.order.push(`update:${String(body.visibility)}`)
      return { data: { audit: { version: 2 } } }
    })
    h.publishMyPost.mockImplementation(async () => { h.order.push('publish'); return { data: { audit: { version: 3 } } } })
    h.selfReviewPost.mockImplementation(async () => { h.order.push('selfReview'); return { data: { audit: { version: 3 } } } })
  })

  it('公開範囲を変更して公開すると、変更後の値を保存してから公開する', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT'))
    const w = await mountPage()
    await w.find('[data-testid="blog-visibility-select"]').setValue('PRIVATE')
    await w.find('[data-testid="blog-publish-now-button"]').trigger('click')
    await flushPromises()
    expect(h.order).toEqual(['update:PRIVATE', 'publish'])
  })

  it('未変更なら保存に visibility を含めない', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT'))
    const w = await mountPage()
    await buttonByText(w, '保存').trigger('click')
    await flushPromises()
    expect(h.updateMyPost.mock.calls[0]![1]).not.toHaveProperty('visibility')
  })

  it('匿名の FOLLOWERS_ONLY 記事は PRIVATE を保存する', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT', 'SOCIAL_PROFILE', 'FOLLOWERS_ONLY'))
    const w = await mountPage()
    await buttonByText(w, '保存').trigger('click')
    await flushPromises()
    expect(h.updateMyPost.mock.calls[0]![1]).toMatchObject({ visibility: 'PRIVATE' })
  })

  it('公開申請の前に、未保存の公開範囲を保存する', async () => {
    h.getEditablePost.mockResolvedValue(post('PENDING_SELF_REVIEW'))
    const w = await mountPage()
    await w.find('[data-testid="blog-visibility-select"]').setValue('PRIVATE')
    await buttonByText(w, '公開申請する').trigger('click')
    await flushPromises()
    expect(h.order).toEqual(['update:PRIVATE', 'selfReview'])
  })

  it('保存中は公開範囲の選択を無効にし、終わると戻す', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT'))
    const w = await mountPage()
    let release: () => void = () => {}
    h.updateMyPost.mockImplementationOnce(() => new Promise((r) => { release = () => r({ data: { audit: { version: 2 } } }) }))
    await buttonByText(w, '保存').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="blog-visibility-select"]').attributes('disabled')).toBeDefined()
    expect(w.find('[data-testid="blog-visibility-busy-notice"]').exists()).toBe(true)
    release()
    await flushPromises()
    expect(w.find('[data-testid="blog-visibility-select"]').attributes('disabled')).toBeUndefined()
  })
})

describe('名義（identity）の取得（CMP-261008-1704 実機E2E）', () => {
  beforeEach(() => {
    h.order.length = 0
    h.getEditablePost.mockReset()
    h.getMyPostIdentity.mockReset()
  })

  it('実名の個人記事: 個人記事 API から identity を取り、FOLLOWERS_ONLY を選べる', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT', 'REAL_NAME'))
    const w = await mountPage()
    expect(h.getMyPostIdentity).toHaveBeenCalledWith(7)
    const values = w.find('[data-testid="blog-visibility-select"]').findAll('option').map(o => o.attributes('value'))
    expect(values).toContain('FOLLOWERS_ONLY')
    expect(w.find('[data-testid="blog-visibility-anonymous-hint"]').exists()).toBe(false)
  })

  it('匿名名義: FOLLOWERS_ONLY を出さず、匿名向けヒントを出す', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT', 'SOCIAL_PROFILE'))
    const w = await mountPage()
    const values = w.find('[data-testid="blog-visibility-select"]').findAll('option').map(o => o.attributes('value'))
    expect(values).not.toContain('FOLLOWERS_ONLY')
    expect(w.find('[data-testid="blog-visibility-anonymous-hint"]').exists()).toBe(true)
  })

  it('identity の取得に失敗したら、FOLLOWERS_ONLY を出さず、ヒントも出さない', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT', 'REAL_NAME'))
    h.getMyPostIdentity.mockRejectedValue(new Error('boom'))
    const w = await mountPage()
    const values = w.find('[data-testid="blog-visibility-select"]').findAll('option').map(o => o.attributes('value'))
    expect(values).not.toContain('FOLLOWERS_ONLY')
    expect(w.find('[data-testid="blog-visibility-anonymous-hint"]').exists()).toBe(false)
  })
})

describe('連打の防止（CMP-261008-1704）', () => {
  beforeEach(() => {
    h.order.length = 0
    h.getEditablePost.mockReset()
    h.updateMyPost.mockReset()
    h.publishMyPost.mockReset()
    h.selfReviewPost.mockReset()
    h.updateMyPost.mockImplementation(async (_id: number, body: Record<string, unknown>) => {
      h.order.push(`update:${String(body.visibility)}`)
      return { data: { audit: { version: 2 } } }
    })
    h.publishMyPost.mockImplementation(async () => { h.order.push('publish'); return { data: { audit: { version: 3 } } } })
    h.selfReviewPost.mockImplementation(async () => { h.order.push('selfReview'); return { data: { audit: { version: 3 } } } })
  })

  it('公開申請の連打で PUT 1 回・PATCH 1 回だけ送る', async () => {
    h.getEditablePost.mockResolvedValue(post('PENDING_SELF_REVIEW'))
    const w = await mountPage()
    const b = buttonByText(w, '公開申請する')
    await b.trigger('click')
    await b.trigger('click')
    await flushPromises()
    expect(h.order.filter(x => x.startsWith('update'))).toHaveLength(1)
    expect(h.order.filter(x => x === 'selfReview')).toHaveLength(1)
  })

  it('今すぐ公開の連打で PUT 1 回・PATCH 1 回だけ送る', async () => {
    h.getEditablePost.mockResolvedValue(post('DRAFT'))
    const w = await mountPage()
    const b = w.find('[data-testid="blog-publish-now-button"]')
    await b.trigger('click')
    await b.trigger('click')
    await flushPromises()
    expect(h.order.filter(x => x.startsWith('update'))).toHaveLength(1)
    expect(h.order.filter(x => x === 'publish')).toHaveLength(1)
  })
})
