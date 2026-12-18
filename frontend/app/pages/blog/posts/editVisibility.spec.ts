import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import Page from './[id]/edit.vue'

// CMP-261008-1704 差し戻し: 編集画面から「公開範囲を変更 → 公開／公開申請」までの連携と、処理中の選択の無効化。

const h = vi.hoisted(() => ({
  getEditablePost: vi.fn(),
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

function post(status: string, identity = 'REAL_NAME', visibility = 'PUBLIC') {
  return {
    data: {
      id: 7, identity,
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
