// @vitest-environment nuxt
import { describe, it, expect, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { defineComponent, nextTick } from 'vue'
import EntityCreateDialog from '~/components/EntityCreateDialog.vue'

mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 2141 } }))
mockNuxtImport('useMatchingApi', () => () => ({ getPrefectures: async () => ({ data: [] }), getCities: async () => ({ data: [] }) }))
mockNuxtImport('useTeamApi', () => () => ({ checkTeamSlugAvailable: async () => ({ available: true }) }))
mockNuxtImport('useOrganizationApi', () => () => ({ checkOrganizationSlugAvailable: async () => ({ available: true }) }))

const InputStub = defineComponent({
  props: ['modelValue'], emits: ['update:modelValue'],
  template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />',
})
const DialogStub = defineComponent({ template: '<div><slot /><slot name="footer" /></div>' })
const options = { props: { entityType: 'team' as const, visible: true }, global: { stubs: { Dialog: DialogStub, InputText: InputStub } } }

describe('チーム作成のURL下書き', () => {
  it('手入力したURLを保存し再表示後の名前変更でも保持する', async () => {
    localStorage.clear()
    const wrapper = await mountSuspended(EntityCreateDialog, options)
    vi.useFakeTimers()
    await wrapper.find('input').setValue('読書会')
    await wrapper.find('[data-testid="entity-create-slug"]').setValue('reading-circle')
    await vi.advanceTimersByTimeAsync(1100)
    wrapper.unmount()
    vi.useRealTimers()
    const restored = await mountSuspended(EntityCreateDialog, options)
    const slug = restored.find<HTMLInputElement>('[data-testid="entity-create-slug"]')
    expect(slug.element.value).toBe('reading-circle')
    await restored.find('input').setValue('別の名前')
    await nextTick()
    expect(slug.element.value).toBe('reading-circle')
    restored.unmount()
  })
  it('旧下書きは名前から候補を生成し、その後も名前に追従する', async () => {
    localStorage.clear()
    localStorage.setItem('entity-create-draft-2141-team', JSON.stringify({ name: 'old-name' }))
    const wrapper = await mountSuspended(EntityCreateDialog, options)
    const slug = wrapper.find<HTMLInputElement>('[data-testid="entity-create-slug"]')
    expect(slug.element.value).toBe('old-name')
    await wrapper.find('input').setValue('new-name')
    expect(slug.element.value).toBe('new-name')
    wrapper.unmount()
  })
  it('手動で空にしたURLも復元する', async () => {
    localStorage.clear()
    localStorage.setItem('entity-create-draft-2141-team', JSON.stringify({ name: 'old-name', slug: '', slugManuallyEdited: true }))
    const wrapper = await mountSuspended(EntityCreateDialog, options)
    const slug = wrapper.find<HTMLInputElement>('[data-testid="entity-create-slug"]')
    expect(slug.element.value).toBe('')
    await wrapper.find('input').setValue('new-name')
    expect(slug.element.value).toBe('')
    wrapper.unmount()
  })

})
