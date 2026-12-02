import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { reactive } from 'vue'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import WaiverPage from './no-show-waivers.vue'

const state = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => state.api)
const routeParams = reactive({ scopeType: 'TEAM', scopeId: '101' })
mockNuxtImport('useRoute', () => () => ({ params: routeParams }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string, params?: { id?: number }) => params?.id === undefined ? key : `${key} #${params.id}` }))
mockNuxtImport('useDatetime', () => () => ({ formatDateTime: (value: string) => value }))
const stubs = {
  PageHeader: true, LoadingBounce: true, DashboardEmptyState: true,
  Paginator: { props: ['first'], emits: ['page'], template: '<button data-testid="pager" :data-first="first" @click="$emit(\'page\', { page: 1 })">next</button>' },
  Button: { props: ['label', 'disabled'], emits: ['click'], template: '<button :disabled="disabled" @click="$emit(\'click\')">{{ label }}</button>' },
  Checkbox: { props: ['modelValue', 'value', 'inputId', 'disabled'], emits: ['update:modelValue'], template: '<input type="checkbox" :id="inputId" :disabled="disabled" @change="$emit(\'update:modelValue\', [$props.value])">' },
  Textarea: { props: ['modelValue'], emits: ['update:modelValue'], template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' },
}
const reason = '理'.repeat(150)
const candidate = { noShowRecordId: 17, recordedAt: '2026-11-20T00:00:00Z' }
function button(wrapper: Awaited<ReturnType<typeof mountSuspended>>, label: string) {
  const found = wrapper.findAll('button').find((item: { text: () => string }) => item.text() === label)
  if (!found) throw new Error(`button missing: ${label}`)
  return found
}
beforeEach(() => {
  routeParams.scopeType = 'TEAM'; routeParams.scopeId = '101'
  state.api.mockReset().mockImplementation(async (url: string, options?: { method?: string }) => {
    if (url.includes('no-show-waiver-anchors')) return { data: [{ anchorRecordId: 17, targetDisplayName: 'A', recordedAt: candidate.recordedAt }], meta: { total: 1 } }
    if (url.endsWith('/candidates')) return { data: [candidate] }
    if (url.endsWith('/preview')) return { data: { selectedCount: 1, outcome: 'CONTINUES', previewFingerprint: 'v1' } }
    if (options?.method === 'POST') throw { statusCode: 409 }
    throw new Error(`unexpected request ${url}`)
  })
})
describe('欠席免除の試算と競合', () => {
  it('選択は初期空で、409後に理由を保持して再試算できる', async () => {
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    await wrapper.find('button').trigger('click')
    await flushPromises()
    expect(wrapper.find('input[type="checkbox"]').exists()).toBe(true)
    expect(wrapper.get('label[for="absence-17"]').classes()).toContain('min-h-11')
    expect(button(wrapper, 'recruitment.waiver.preview').attributes('disabled')).toBeDefined()
    await wrapper.find('input[type="checkbox"]').trigger('change')
    await button(wrapper, 'recruitment.waiver.preview').trigger('click')
    await flushPromises()
    await wrapper.find('textarea').setValue(reason)
    await button(wrapper, 'recruitment.waiver.confirm').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('recruitment.waiver.stale')
    expect(wrapper.text()).not.toContain('recruitment.waiver.continues')
    await wrapper.find('input[type="checkbox"]').trigger('change')
    await button(wrapper, 'recruitment.waiver.preview').trigger('click')
    await flushPromises()
    expect((wrapper.find('textarea').element as HTMLTextAreaElement).value).toBe(reason)
  })
})


describe('候補一覧のページ送り', () => {
  it('ページ変更後も表示位置と結果が一致し、対象変更時は先頭へ戻る', async () => {
    state.api.mockImplementation(async (url: string) => {
      if (!url.includes('no-show-waiver-anchors')) throw new Error(`unexpected request ${url}`)
      const second = url.includes('page=1')
      return { data: [{ anchorRecordId: second ? 22 : 11, targetDisplayName: second ? 'Page Two' : 'Page One', recordedAt: candidate.recordedAt }], meta: { total: 41 } }
    })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    expect(wrapper.get('[data-testid="pager"]').attributes('data-first')).toBe('0')
    await wrapper.get('[data-testid="pager"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="pager"]').attributes('data-first')).toBe('20')
    expect(wrapper.text()).toContain('Page Two')
    routeParams.scopeId = '202'
    await flushPromises()
    expect(wrapper.get('[data-testid="pager"]').attributes('data-first')).toBe('0')
    expect(wrapper.text()).toContain('Page One')
    expect(state.api).toHaveBeenLastCalledWith('/api/v1/scopes/TEAM/202/no-show-waiver-anchors?page=0')
  })
})


describe('対象名がない記録', () => {
  it('不明な利用者として表示し、nullやundefinedを表示しない', async () => {
    state.api.mockResolvedValue({ data: [{ anchorRecordId: 17, targetDisplayName: null, recordedAt: candidate.recordedAt }], meta: { total: 1 } })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    expect(wrapper.text()).toContain('recruitment.cancellationFeeWaive.unknownUser')
    expect(wrapper.text()).not.toContain('null')
    expect(wrapper.text()).not.toContain('undefined')
  })
})


describe('対象一覧の応答検証', () => {
  it('空配列とtotal 0は正常な空一覧として表示する', async () => {
    state.api.mockResolvedValue({ data: [], meta: { total: 0 } })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(false)
  })
  it.each([{ meta: { total: 0 } }, { data: [], meta: {} }, { data: [{ recordedAt: candidate.recordedAt }], meta: { total: 1 } }])('必須情報が欠ける応答はエラーとする', async (data) => {
    state.api.mockResolvedValue(data)
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
  })
})


describe('試算結果の検証', () => {
  it('fingerprintが欠けた試算では確定へ進めない', async () => {
    state.api.mockImplementation(async (url: string) => {
      if (url.includes('no-show-waiver-anchors')) return { data: [{ anchorRecordId: 17, targetDisplayName: 'A', recordedAt: candidate.recordedAt }], meta: { total: 1 } }
      if (url.endsWith('/candidates')) return { data: [candidate] }
      if (url.endsWith('/preview')) return { data: { selectedCount: 1, outcome: 'CONTINUES' } }
      throw new Error('想定外のリクエスト')
    })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    await wrapper.find('button').trigger('click'); await flushPromises()
    await wrapper.find('input[type="checkbox"]').trigger('change')
    await button(wrapper, 'recruitment.waiver.preview').trigger('click'); await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
    expect(wrapper.find('textarea').exists()).toBe(false)
  })
})


describe('確定応答の検証', () => {
  it('操作IDが欠けた応答では成功を表示せず理由を保持する', async () => {
    state.api.mockImplementation(async (url: string, options?: { method?: string }) => {
      if (url.includes('no-show-waiver-anchors')) return { data: [{ anchorRecordId: 17, targetDisplayName: 'A', recordedAt: candidate.recordedAt }], meta: { total: 1 } }
      if (url.endsWith('/candidates')) return { data: [candidate] }
      if (url.endsWith('/preview')) return { data: { selectedCount: 1, outcome: 'CONTINUES', previewFingerprint: 'a'.repeat(64) } }
      if (options?.method === 'POST') return { data: { selectedCount: 1, outcome: 'LIFTED' } }
      throw new Error('想定外のリクエスト')
    })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    await wrapper.find('button').trigger('click'); await flushPromises()
    await wrapper.find('input[type="checkbox"]').trigger('change')
    await button(wrapper, 'recruitment.waiver.preview').trigger('click'); await flushPromises()
    await wrapper.find('textarea').setValue(reason)
    await button(wrapper, 'recruitment.waiver.confirm').trigger('click'); await flushPromises()
    expect(wrapper.find('[role="alert"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('recruitment.waiver.lifted')
    expect((wrapper.find('textarea').element as HTMLTextAreaElement).value).toBe(reason)
  })
})


describe('同じ利用者と日時の欠席記録', () => {
  it('欠席記録IDで一覧と候補を区別し、選んだ記録だけを試算する', async () => {
    const records = [17, 18].map(noShowRecordId => ({ noShowRecordId, recordedAt: candidate.recordedAt }))
    state.api.mockImplementation(async (url: string) => {
      if (url.includes('no-show-waiver-anchors')) return { data: records.map(record => ({ anchorRecordId: record.noShowRecordId, targetDisplayName: 'A', recordedAt: record.recordedAt })), meta: { total: 2 } }
      if (url.endsWith('/candidates')) return { data: records }
      if (url.endsWith('/preview')) return { data: { selectedCount: 1, outcome: 'CONTINUES', previewFingerprint: 'v1' } }
      throw new Error(`unexpected request ${url}`)
    })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    const anchors = wrapper.findAll('button')
    expect(anchors[0]!.text()).toContain('recruitment.waiver.recordId #17')
    expect(anchors[1]!.text()).toContain('recruitment.waiver.recordId #18')
    await anchors[1]!.trigger('click'); await flushPromises()
    expect(wrapper.get('label[for="absence-17"]').text()).toContain('recruitment.waiver.recordId #17')
    expect(wrapper.get('label[for="absence-18"]').text()).toContain('recruitment.waiver.recordId #18')
    await wrapper.get('#absence-18').trigger('change')
    await button(wrapper, 'recruitment.waiver.preview').trigger('click'); await flushPromises()
    expect(state.api).toHaveBeenCalledWith('/api/v1/scopes/TEAM/101/no-shows/18/waivers/preview', { method: 'POST', body: { selectedNoShowIds: [18] } })
  })
})


describe('免除完了後の原本導線', () => {
  it('同じスコープの操作原本へのリンクを表示する', async () => {
    const operationId = '01234567-89ab-cdef-0123-456789abcdef'
    state.api.mockImplementation(async (url: string, options?: { method?: string }) => {
      if (url.includes('no-show-waiver-anchors')) return { data: [{ anchorRecordId: 17, targetDisplayName: 'A', recordedAt: candidate.recordedAt }], meta: { total: 1 } }
      if (url.endsWith('/candidates')) return { data: [candidate] }
      if (url.endsWith('/preview')) return { data: { selectedCount: 1, outcome: 'CONTINUES', previewFingerprint: 'a'.repeat(64) } }
      if (options?.method === 'POST') return { data: { operationId, selectedCount: 1, outcome: 'CONTINUES' } }
      throw new Error(`unexpected request ${url}`)
    })
    const wrapper = await mountSuspended(WaiverPage, { global: { stubs } })
    await flushPromises()
    await wrapper.find('button').trigger('click'); await flushPromises()
    await wrapper.get('#absence-17').trigger('change')
    await button(wrapper, 'recruitment.waiver.preview').trigger('click'); await flushPromises()
    await wrapper.find('textarea').setValue(reason)
    await button(wrapper, 'recruitment.waiver.confirm').trigger('click'); await flushPromises()
    expect(wrapper.get('a').attributes('href')).toBe(`/scopes/TEAM/101/waiver-audit/${operationId}`)
    expect(wrapper.get('a').text()).toBe('recruitment.waiver.audit')
  })
})
