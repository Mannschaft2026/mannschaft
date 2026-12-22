import { describe, expect, it } from 'vitest'
import { defineComponent, h } from 'vue'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import RecruitmentCancellationPolicyEditor from './RecruitmentCancellationPolicyEditor.vue'
import RecruitmentTemplateEditor from './RecruitmentTemplateEditor.vue'
import type { CancellationPolicyResponse, RecruitmentTemplate } from '~/types/recruitment'

const stubs = {
  Button: defineComponent({
    props: ['label', 'disabled', 'loading'],
    setup(props, { attrs }) {
      return () => h('button', { ...attrs, disabled: props.disabled || props.loading }, props.label)
    },
  }),
  Select: defineComponent({
    props: ['inputId', 'modelValue', 'options'],
    emits: ['update:modelValue'],
    setup(props, { emit }) {
      return () => h('select', {
        id: props.inputId,
        value: props.modelValue,
        onChange({ target }: Event) {
          if (target instanceof HTMLSelectElement) {
            const selected = props.options.find((option: { value: string | number }) => String(option.value) === target.value)
            emit('update:modelValue', selected?.value)
          }
        },
      }, props.options.map((option: { value: string | number; label: string }) =>
        h('option', { value: option.value }, option.label),
      ))
    },
  }),
}

const policy: CancellationPolicyResponse = {
  id: 10,
  scopeType: 'TEAM',
  scopeId: '42',
  isTemplatePolicy: true,
  freeUntilHoursBefore: 48,
  policyName: 'Test',
  createdBy: 1,
  createdAt: '2026-12-04T00:00',
  updatedAt: '2026-12-04T00:00',
  tiers: [{ id: 11, policyId: 10, tierOrder: 1, appliesAtOrBeforeHours: 24, feeType: 'PERCENTAGE', feeValue: 50 }],
}
const row: RecruitmentTemplate = {
  id: 20,
  scope: { categoryId: 1, scopeId: 42, scopeType: 'TEAM' },
  content: { templateName: 'Practice', title: 'Practice' },
  defaultSettings: {
    defaultCapacity: 8,
    defaultMinCapacity: 4,
    defaultDurationMinutes: 60,
    defaultApplicationDeadlineHours: 24,
    defaultAutoCancelHours: 6,
    participationType: 'INDIVIDUAL',
  },
  defaultResource: { defaultCancellationPolicyId: 10, defaultLocation: 'Gym', defaultVisibility: 'SCOPE_ONLY' },
}

describe('CMP-261005-2102 編集フォーム', () => {
  it('テンプレートの未変更参照は省き、明示解除は専用フラグを送る', async () => {
    const wrapper = await mountSuspended(RecruitmentTemplateEditor, {
      props: { row, categories: [], policies: [policy], scope: 'TEAM', saving: false },
      global: { stubs },
    })
    await wrapper.get('form').trigger('submit')
    const retained = wrapper.emitted('update')?.[0]?.[1]
    expect(retained).toBeDefined()
    expect(retained).not.toHaveProperty('defaultCancellationPolicyId')
    expect(retained).not.toHaveProperty('clearDefaultCancellationPolicy')

    await wrapper.get('#template-policy').setValue('clear')
    await wrapper.get('form').trigger('submit')
    expect(wrapper.emitted('update')?.[1]?.[1]).toMatchObject({ clearDefaultCancellationPolicy: true })
  })

  it('段階に触れない編集は項目を省き、全削除は空配列を送る', async () => {
    const wrapper = await mountSuspended(RecruitmentCancellationPolicyEditor, {
      props: { policy, saving: false },
      global: { stubs },
    })
    await wrapper.get('form').trigger('submit')
    expect(wrapper.emitted('save')?.[0]?.[0]).not.toHaveProperty('tiers')
    await wrapper.get('fieldset button').trigger('click')
    await wrapper.get('form').trigger('submit')
    expect(wrapper.emitted('save')?.[1]?.[0]).toMatchObject({ tiers: [] })
  })

  it('場所が未設定の既存テンプレートを修正して保存できる', async () => {
    const wrapper = await mountSuspended(RecruitmentTemplateEditor, {
      props: { row: { ...row, defaultResource: { defaultVisibility: 'SCOPE_ONLY' } }, categories: [], policies: [], scope: 'TEAM', saving: false },
      global: { stubs },
    })
    await wrapper.get('form').trigger('submit')
    expect(wrapper.emitted('update')).toBeUndefined()
    await wrapper.get('#template-location').setValue('Gym')
    await wrapper.get('form').trigger('submit')
    expect(wrapper.emitted('update')?.[0]?.[1]).toMatchObject({ defaultLocation: 'Gym' })
  })
})
