import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { useNuxtApp, useState } from '#app'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import SurveyList from '~/components/survey/SurveyList.vue'
import DashboardErrorState from '~/components/DashboardErrorState.vue'

const { getSurveys } = vi.hoisted(() => ({ getSurveys: vi.fn() }))
mockNuxtImport('useSurveyApi', () => () => ({ getSurveys }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const item = { id: 1, status: 'PUBLISHED', content: { title: 'First' }, stats: { responseCount: 2 } }
const wrappers: Array<{ unmount: () => void }> = []
async function render() {
  const wrapper = await mountSuspended(SurveyList, {
    props: { scopeType: 'TEAM', scopeId: '1' },
    global: { stubs: {
      Button: { props: ['label'], template: '<button><slot />{{ label }}</button>' },
      Select: { props: ['modelValue'], emits: ['update:modelValue'], template: '<button @click="$emit(\'update:modelValue\', \'DRAFT\')">filter</button>' },
      LoadingBounce: true,
      Badge: true,
      DashboardErrorState,
    } },
  })
  wrappers.push(wrapper)
  await flushPromises()
  return wrapper
}
beforeEach(() => {
  getSurveys.mockReset()
  useNuxtApp().runWithContext(() => { useState<boolean>('scope-not-found').value = false })
})
afterEach(() => wrappers.splice(0).forEach(w => w.unmount()))

describe('survey list loading', () => {
  it.each([403, 404])('%s replaces the list with scope not found', async (statusCode) => {
    getSurveys.mockResolvedValueOnce({ data: [item] }).mockRejectedValueOnce({ statusCode })
    const w = await render()
    await w.get('[data-testid="survey-status-filter"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="scope-not-found"]').exists()).toBe(true)
    expect(useNuxtApp().runWithContext(() => useState<boolean>('scope-not-found').value)).toBe(true)
    expect(w.find('[data-testid="survey-list-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="survey-create-button"]').exists()).toBe(false)
    expect(w.find('[data-testid="survey-status-filter"]').exists()).toBe(false)
    expect(w.find('[data-testid="survey-item-1"]').exists()).toBe(false)
    expect(w.text()).not.toContain('surveys.list.empty')
  })
  it('keeps the feature disabled display for a closed feature', async () => {
    getSurveys.mockRejectedValue({ statusCode: 403, data: { error: { code: 'FEATURE_GATE_001' } } })
    const w = await render()
    expect(w.find('[data-testid="scope-not-found"]').exists()).toBe(false)
    expect(useNuxtApp().runWithContext(() => useState<boolean>('scope-not-found').value)).toBe(false)
    expect(w.text()).toContain('loadErrorState.states.featureDisabled.title')
  })
  it('loads only the final pair when both scope props change', async () => {
    getSurveys.mockResolvedValue({ data: [] })
    const w = await render()
    getSurveys.mockClear()
    await w.setProps({ scopeType: 'ORGANIZATION', scopeId: '2' })
    await flushPromises()
    expect(getSurveys).toHaveBeenCalledTimes(1)
    expect(getSurveys).toHaveBeenCalledWith('ORGANIZATION', '2', undefined)
  })
  it('successful empty and nonempty lists retain their normal controls', async () => {
    getSurveys.mockResolvedValueOnce({ data: [] }).mockResolvedValueOnce({ data: [item] })
    const w = await render()
    expect(w.text()).toContain('surveys.list.empty')
    expect(w.find('[data-testid="survey-create-button"]').exists()).toBe(true)
    await w.get('[data-testid="survey-status-filter"]').trigger('click')
    await flushPromises()
    expect(getSurveys).toHaveBeenLastCalledWith('TEAM', '1', 'DRAFT')
    expect(w.find('[data-testid="survey-item-1"]').exists()).toBe(true)
    expect(w.text()).not.toContain('surveys.list.empty')
  })
  it('retry recovers from failure and restores the list', async () => {
    getSurveys.mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce({ data: [item] })
    const w = await render()
    await w.get('[data-testid="survey-list-error"] button').trigger('click')
    await flushPromises()
    expect(getSurveys).toHaveBeenCalledTimes(2)
    expect(w.find('[data-testid="survey-list-error"]').exists()).toBe(false)
    expect(w.find('[data-testid="survey-item-1"]').exists()).toBe(true)
    expect(w.find('[data-testid="survey-create-button"]').exists()).toBe(true)
  })
  it('ignores a delayed result from the previous scope', async () => {
    let resolveOld!: (value: unknown) => void
    getSurveys.mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve })).mockResolvedValueOnce({ data: [] })
    const w = await render()
    await w.setProps({ scopeId: '2' })
    await flushPromises()
    resolveOld({ data: [item] })
    await flushPromises()
    expect(w.find('[data-testid="survey-item-1"]').exists()).toBe(false)
    expect(w.text()).toContain('surveys.list.empty')
  })
  it('ignores a denied response from the previous scope', async () => {
    let rejectOld!: (reason: unknown) => void
    getSurveys.mockReturnValueOnce(new Promise((_resolve, reject) => { rejectOld = reject })).mockResolvedValueOnce({ data: [] })
    const w = await render()
    await w.setProps({ scopeId: '2' })
    rejectOld({ statusCode: 403 })
    await flushPromises()
    expect(useNuxtApp().runWithContext(() => useState<boolean>('scope-not-found').value)).toBe(false)
    expect(w.text()).toContain('surveys.list.empty')
  })
  it('a failed refresh hides previously loaded data and can recover', async () => {
    getSurveys.mockResolvedValueOnce({ data: [item] }).mockRejectedValueOnce(new Error('network')).mockResolvedValueOnce({ data: [] })
    const w = await render()
    await w.get('[data-testid="survey-status-filter"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="survey-item-1"]').exists()).toBe(false)
    expect(w.find('[data-testid="survey-create-button"]').exists()).toBe(false)
    expect(w.find('[data-testid="survey-list-error"]').exists()).toBe(true)
    await w.setProps({ scopeId: '2' })
    await flushPromises()
    expect(w.find('[data-testid="survey-list-error"]').exists()).toBe(false)
    expect(w.text()).toContain('surveys.list.empty')
  })
  it('ignores an older filter response after refresh', async () => {
    let resolveOld!: (value: unknown) => void
    getSurveys.mockResolvedValueOnce({ data: [] })
      .mockReturnValueOnce(new Promise(resolve => { resolveOld = resolve }))
      .mockResolvedValueOnce({ data: [item] })
    const w = await render()
    await w.get('[data-testid="survey-status-filter"]').trigger('click')
    // Parent refresh may overlap with a filter request.
    ;(w.vm as unknown as { refresh: () => Promise<void> }).refresh()
    await flushPromises()
    resolveOld({ data: [] })
    await flushPromises()
    expect(w.find('[data-testid="survey-item-1"]').exists()).toBe(true)
    expect(w.text()).not.toContain('surveys.list.empty')
  })

})
