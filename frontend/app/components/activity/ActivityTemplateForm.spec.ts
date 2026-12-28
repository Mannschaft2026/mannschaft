import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import ActivityTemplateForm from './ActivityTemplateForm.vue'
import type { ActivityTemplate } from '~/types/activity'

const { createTemplate, updateTemplate } = vi.hoisted(() => ({
  createTemplate: vi.fn(),
  updateTemplate: vi.fn(),
}))
mockNuxtImport('useActivityApi', () => () => ({ createTemplate, updateTemplate }))
mockNuxtImport('useNotification', () => () => ({ showError: vi.fn(), showSuccess: vi.fn() }))
mockNuxtImport('useConfirm', () => () => ({ require: vi.fn() }))

const template: ActivityTemplate = {
  id: 11, scopeType: 'TEAM', scopeId: 7, name: 'Template', description: null, icon: null, color: null,
  isParticipantRequired: false, defaultVisibility: null, sortOrder: 0, createdAt: '', updatedAt: '',
  fields: [
    { id: 1, fieldKey: 'choice', fieldLabel: 'Choice', fieldType: 'SELECT', isRequired: true, isAggregatable: false, optionsJson: '["A","B"]', unit: null, placeholder: 'Choose', sortOrder: 0 },
    { id: 2, fieldKey: 'duration', fieldLabel: 'Duration', fieldType: 'NUMBER', isRequired: false, isAggregatable: true, optionsJson: null, unit: 'min', placeholder: 'Minutes', sortOrder: 1 },
  ],
}

const wrappers: VueWrapper[] = []
async function mountForm(canManageEffortSettings = false) {
  const wrapper = await mountSuspended(ActivityTemplateForm, {
    props: { visible: true, template, scopeType: 'TEAM', scopeId: 7, canManageEffortSettings },
    global: {
      stubs: {
        Dialog: { template: '<div><slot /><slot name="footer" /></div>' },
        EffortTemplateSettingsSection: { template: '<div data-testid="effort-settings" />' },
      },
    },
  })
  wrappers.push(wrapper)
  return wrapper
}

describe('活動テンプレートの狭幅編集（CMP-261120-0622）', () => {
  beforeEach(() => {
    createTemplate.mockReset()
    updateTemplate.mockReset().mockResolvedValue(undefined)
  })
  afterEach(() => {
    wrappers.splice(0).forEach(wrapper => wrapper.unmount())
  })

  it('縦配置でも各入力とチェック項目を識別できるラベルを持つ', async () => {
    const wrapper = await mountForm()
    for (const key of ['choice', 'duration']) {
      for (const part of ['name', 'type', 'required', 'aggregatable']) {
        const id = `activity-template-field-${key}-${part}`
        expect(wrapper.find(`[id="${id}"]`).exists(), id).toBe(true)
        expect(wrapper.find(`label[for="${id}"]`).text()).not.toBe('')
      }
    }
    const optionsId = 'activity-template-field-choice-options'
    expect(wrapper.find(`[id="${optionsId}"]`).exists()).toBe(true)
    expect(wrapper.find(`label[for="${optionsId}"]`).text()).not.toBe('')
  })

  it('項目名・選択肢の編集と削除後も fieldKey・単位・削除指定の送信契約を保つ', async () => {
    const wrapper = await mountForm()
    await wrapper.get('#activity-template-field-choice-name').setValue('Renamed')
    await wrapper.get('#activity-template-field-choice-options').setValue('A, C')
    const remove = wrapper.findAll('button').filter(button => button.attributes('aria-label') === wrapper.vm.$t('button.delete'))
    await remove[1]!.trigger('click')
    const save = wrapper.findAll('button').find(button => button.text() === wrapper.vm.$t('button.save'))!
    await save.trigger('click')
    await flushPromises()
    expect(updateTemplate).toHaveBeenCalledExactlyOnceWith(11, {
      name: 'Template', description: undefined, removedFieldKeys: ['duration'],
      fields: [{ fieldKey: 'choice', fieldLabel: 'Renamed', fieldType: 'SELECT', isRequired: true, isAggregatable: false, optionsJson: '["A","C"]', unit: null, placeholder: 'Choose' }],
    })
    expect(createTemplate).not.toHaveBeenCalled()
    expect(wrapper.emitted('saved')).toHaveLength(1)
  })

  it('指標設定は既存の管理資格があるときだけ表示する', async () => {
    const denied = await mountForm()
    expect(denied.find('[data-testid="effort-settings"]').exists()).toBe(false)
    const allowed = await mountForm(true)
    expect(allowed.find('[data-testid="effort-settings"]').exists()).toBe(true)
  })
})
