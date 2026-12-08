// @vitest-environment happy-dom
import { mount } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { describe, expect, it } from 'vitest'
import ShiftVisualReviewModal from '~/components/shift/ShiftVisualReviewModal.vue'

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

function renderReview() {
  return mount(ShiftVisualReviewModal, {
    props: {
      visible: true,
      rows: [{ id: 701, member: 'メンバーB', slot: '11月1日 09:00–10:00 受付' }],
      busy: false,
      reviewed: false,
    },
    global: {
      mocks: { $t: (key: string) => key },
      stubs: {
        Dialog: { template: '<div><slot /><slot name="footer" /></div>' },
        Button: { props: ['label', 'disabled'], template: '<button :disabled="disabled">{{ label }}</button>' },
        Checkbox: {
          props: ['inputId', 'modelValue', 'value'],
          emits: ['update:modelValue'],
          template: '<input :id="inputId" type="checkbox" @change="$emit(\'update:modelValue\', [...modelValue, value])">',
        },
        Textarea: {
          props: ['modelValue'],
          emits: ['update:modelValue'],
          template: '<textarea :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
        },
      },
    },
  })
}

describe('ShiftVisualReviewModal', () => {
  it('担当者と枠を表示し、チェック後に空白メモと500文字を送れる。超過は送らない', async () => {
    const wrapper = renderReview()
    expect(wrapper.get('[data-testid="auto-assign-review-proposals"]').text())
      .toContain('メンバーB11月1日 09:00–10:00 受付')
    const submit = wrapper.get<HTMLButtonElement>('[data-testid="auto-assign-review-submit"]')
    expect(submit.element.disabled).toBe(true)
    for (const checkbox of wrapper.findAll('input[type="checkbox"]')) {
      await checkbox.setValue(true)
    }

    const note = wrapper.get('textarea')
    await note.setValue('  ')
    await submit.trigger('click')
    const maxLengthNote = 'あ'.repeat(500)
    await note.setValue(maxLengthNote)
    await submit.trigger('click')
    await note.setValue(maxLengthNote + 'あ')
    expect(submit.element.disabled).toBe(true)
    await submit.trigger('click')

    expect(wrapper.emitted('submit')).toEqual([[undefined], [maxLengthNote]])
  })
})
