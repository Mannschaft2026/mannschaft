import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import type { Component } from 'vue'
import FormSubmissionForm from '~/components/form/FormSubmissionForm.vue'
import FormSubmissionList from '~/components/form/FormSubmissionList.vue'
import FormTemplateList from '~/components/form/FormTemplateList.vue'

/**
 * CMP-261226-0021: 回答ダイアログの初回表示（O-4）と、一覧の取得失敗の表示（O-3）。
 * 画面はカードを押した時点で `v-if` により回答ダイアログを `visible=true` で新規マウントする。
 * scopeId は画面が slug から解決した数値 ID（CMP-261226-0551）。
 */
const { getTemplate, listTemplates, listMySubmissions, listTemplateSubmissions } = vi.hoisted(() => ({
  getTemplate: vi.fn(),
  listTemplates: vi.fn(),
  listMySubmissions: vi.fn(),
  listTemplateSubmissions: vi.fn(),
}))
mockNuxtImport('useFormApi', () => () => ({ getTemplate, listTemplates, listMySubmissions, listTemplateSubmissions }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: vi.fn(), info: vi.fn(), warn: vi.fn() }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn(), getFieldErrors: () => ({}) }))

const stubs = { Dialog: { props: ['visible'], template: '<section v-if="visible"><slot /><slot name="footer" /></section>' } }
const template = (id: number) => ({
  data: { id, content: { description: `説明${id}` }, editPolicy: { allowEditAfterSubmit: false }, fields: [{ id, fieldKey: `k${id}`, fieldLabel: `項目${id}`, fieldType: 'TEXT', isRequired: false }] },
})
const empty = { data: [], meta: { total: 0 } }

beforeEach(() => {
  getTemplate.mockReset().mockImplementation(async (_s: string, _i: string, id: number) => template(id))
  listTemplates.mockReset().mockResolvedValue(empty)
  listMySubmissions.mockReset().mockResolvedValue(empty)
  listTemplateSubmissions.mockReset().mockResolvedValue(empty)
})

describe.each(['team', 'organization'] as const)('回答ダイアログ（%s）', (scopeType) => {
  const mountForm = async () => {
    const wrapper = await mountSuspended(FormSubmissionForm, {
      props: { scopeType, scopeId: 42, templateId: 1, visible: true },
      global: { stubs },
    })
    await flushPromises()
    return wrapper
  }

  it('visible=true で新規マウントした初回から内容が出る', async () => {
    const wrapper = await mountForm()
    expect(getTemplate).toHaveBeenCalledWith(scopeType, 42, 1)
    expect(wrapper.text()).toContain('項目1')
  })

  it('閉じて別のテンプレートを開くと、そのテンプレートの内容になる', async () => {
    const wrapper = await mountForm()
    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true, templateId: 2 })
    await flushPromises()
    expect(wrapper.text()).toContain('項目2')
    expect(wrapper.text()).not.toContain('項目1')
  })

  it('開き直すと取り直して内容が出る', async () => {
    const wrapper = await mountForm()
    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true })
    await flushPromises()
    expect(getTemplate).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('項目1')
  })

  it('前のテンプレートの遅い応答で上書きされない', async () => {
    let release: (v: unknown) => void = () => {}
    getTemplate.mockImplementationOnce(() => new Promise((r) => { release = r }))
    const wrapper = await mountForm()
    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true, templateId: 2 })
    await flushPromises()
    release(template(1))
    await flushPromises()
    expect(wrapper.text()).toContain('項目2')
    expect(wrapper.text()).not.toContain('項目1')
  })

  it('切替先の取得に失敗したら、前のテンプレートを出したままにしない', async () => {
    const wrapper = await mountForm()
    getTemplate.mockRejectedValueOnce(new Error('network'))
    await wrapper.setProps({ visible: false })
    await wrapper.setProps({ visible: true, templateId: 2 })
    await flushPromises()
    expect(wrapper.text()).not.toContain('項目1')
  })
})

const LISTS = [
  ['テンプレート一覧', FormTemplateList, { canEdit: true }, listTemplates, 'form-template-list-error-state'],
  ['自分の提出一覧', FormSubmissionList, {}, listMySubmissions, 'form-submission-list-error-state'],
  ['テンプレートの提出一覧', FormSubmissionList, { templateId: 1 }, listTemplateSubmissions, 'form-submission-list-error-state'],
] as const

describe.each(['team', 'organization'] as const)('一覧の取得失敗（%s）', (scopeType) => {
  it.each(LISTS)('%s: 404/403/通信断は空一覧と区別して出し、再試行で直る', async (_, component, props, list, testid) => {
    for (const failure of [{ statusCode: 404 }, { statusCode: 403 }, new TypeError('Failed to fetch')]) {
      list.mockReset().mockRejectedValueOnce(failure).mockResolvedValue(empty)
      const wrapper = await mountSuspended(component as Component, { props: { scopeType, scopeId: 42, ...props } })
      await flushPromises()
      expect(wrapper.find(`[data-testid="${testid}"]`).exists()).toBe(true)
      expect(wrapper.find('table').exists()).toBe(false)
      await wrapper.find(`[data-testid="${testid}-retry"]`).trigger('click')
      await flushPromises()
      expect(list).toHaveBeenCalledTimes(2)
      expect(wrapper.find(`[data-testid="${testid}"]`).exists()).toBe(false)
      expect(wrapper.find('table').exists()).toBe(true)
      wrapper.unmount()
    }
  })
})
