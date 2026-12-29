import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import Page from './index.vue'

const mocks = vi.hoisted(() => ({
  personal: vi.fn(),
  shared: vi.fn(),
  create: vi.fn(),
  navigate: vi.fn(),
}))
mockNuxtImport('useCorkboardApi', () => () => ({
  getMyBoards: mocks.personal,
  getSharedTeamBoards: mocks.shared,
  createMyBoard: mocks.create,
}))
mockNuxtImport('navigateTo', () => mocks.navigate)

beforeEach(() => {
  vi.clearAllMocks()
  mocks.personal.mockResolvedValue({ data: [] })
  mocks.shared.mockResolvedValue({ data: { content: [], page: 0, size: 20, hasNext: false } })
})

describe('corkboard list', () => {
  it('keeps the personal list visible and retries only the failed shared list', async () => {
    mocks.personal.mockResolvedValue({
      data: [
        {
          id: 3,
          name: 'Personal',
          scope: { scopeType: 'PERSONAL', scopeId: null },
          settings: { backgroundStyle: 'CORK' },
        },
      ],
    })
    mocks.shared
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ data: { content: [], page: 0, size: 20, hasNext: false } })
    const wrapper = await mountSuspended(Page)
    await flushPromises()
    expect(wrapper.text()).toContain('Personal')
    await wrapper.find('[role="alert"] button').trigger('click')
    await flushPromises()
    expect(mocks.shared).toHaveBeenCalledTimes(2)
    expect(mocks.personal).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('Personal')
  })

  it('rejects blank and overlong names and submits only once while pending', async () => {
    mocks.create.mockReturnValue(new Promise(() => {}))
    const wrapper = await mountSuspended(Page)
    await flushPromises()
    const input = wrapper.find('#board-name')
    await input.setValue('   ')
    await wrapper.find('form').trigger('submit')
    await input.setValue('a'.repeat(101))
    await wrapper.find('form').trigger('submit')
    expect(mocks.create).not.toHaveBeenCalled()
    await input.setValue('a'.repeat(100))
    await wrapper.find('form').trigger('submit')
    await wrapper.find('form').trigger('submit')
    expect(mocks.create).toHaveBeenCalledTimes(1)
    expect(mocks.create).toHaveBeenCalledWith({ name: 'a'.repeat(100) })
  })

  it('keeps a failed name for retry and opens the created board', async () => {
    mocks.create
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ data: { id: 42 } })
    const wrapper = await mountSuspended(Page)
    await flushPromises()
    await wrapper.find('#board-name').setValue('Ideas')
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect((wrapper.find('#board-name').element as HTMLInputElement).value).toBe('Ideas')
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(mocks.create).toHaveBeenCalledTimes(2)
    expect(mocks.navigate).toHaveBeenCalledWith('/corkboard/42')
  })

  it('retries the requested shared page while keeping the previous page', async () => {
    mocks.shared
      .mockResolvedValueOnce({
        data: {
          content: [{ board: { id: 5, name: 'Shared' }, teamName: 'Team A' }],
          page: 0,
          size: 20,
          hasNext: true,
        },
      })
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ data: { content: [], page: 1, size: 20, hasNext: false } })
    const wrapper = await mountSuspended(Page)
    await flushPromises()
    await wrapper.get('[data-testid="corkboard-next-page"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('Team A')
    await wrapper.find('[role="alert"] button').trigger('click')
    await flushPromises()
    expect(mocks.shared).toHaveBeenNthCalledWith(2, 1)
    expect(mocks.shared).toHaveBeenNthCalledWith(3, 1)
  })
})
