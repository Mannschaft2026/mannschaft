import { describe, expect, it } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import BlogVisibilitySelect from './BlogVisibilitySelect.vue'

// CMP-261008-1704: ブログ記事の公開範囲の選択。FOLLOWERS_ONLY は個人ブログ＋実名のときだけ出す。

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

const stubs = {
  Select: {
    props: ['modelValue', 'options', 'optionLabel', 'optionValue', 'disabled'],
    emits: ['update:modelValue'],
    template: '<select v-bind="$attrs" :value="modelValue" @change="$emit(\'update:modelValue\', $event.target.value)"><option v-for="o in options" :key="o[optionValue]" :value="o[optionValue]">{{ o[optionLabel] }}</option></select>',
  },
}

function mountSelect(props: { modelValue: string, isPersonal: boolean, identity: string | null, downgraded?: boolean }) {
  return mountSuspended(BlogVisibilitySelect, { props, global: { stubs } })
}

function optionValues(wrapper: Awaited<ReturnType<typeof mountSelect>>) {
  return wrapper.findAll('option').map(o => o.attributes('value'))
}

describe('BlogVisibilitySelect（CMP-261008-1704）', () => {
  it('個人＋実名では FOLLOWERS_ONLY を選べる', async () => {
    const wrapper = await mountSelect({ modelValue: 'PRIVATE', isPersonal: true, identity: 'REAL_NAME' })
    expect(optionValues(wrapper)).toContain('FOLLOWERS_ONLY')
  })

  it('匿名名義では FOLLOWERS_ONLY を出さない', async () => {
    const wrapper = await mountSelect({ modelValue: 'PRIVATE', isPersonal: true, identity: 'SOCIAL_PROFILE' })
    expect(optionValues(wrapper)).not.toContain('FOLLOWERS_ONLY')
  })

  it('名義が不明（null）なら匿名向けヒントを出さない', async () => {
    const wrapper = await mountSelect({ modelValue: 'PRIVATE', isPersonal: true, identity: null })
    expect(wrapper.find('[data-testid="blog-visibility-anonymous-hint"]').exists()).toBe(false)
  })

  it('チーム・組織の記事では選択欄そのものを出さない', async () => {
    const wrapper = await mountSelect({ modelValue: 'MEMBERS_ONLY', isPersonal: false, identity: 'REAL_NAME' })
    expect(wrapper.find('[data-testid="blog-visibility-select"]').exists()).toBe(false)
  })

  it('選んだ値を update:modelValue で通知する', async () => {
    const wrapper = await mountSelect({ modelValue: 'PRIVATE', isPersonal: true, identity: 'REAL_NAME' })
    await wrapper.find('[data-testid="blog-visibility-select"]').setValue('FOLLOWERS_ONLY')
    expect(wrapper.emitted('update:modelValue')).toEqual([['FOLLOWERS_ONLY']])
  })

  it('匿名 FOLLOWERS_ONLY を PRIVATE に倒した旨を、理由つきで示す', async () => {
    const wrapper = await mountSelect({ modelValue: 'PRIVATE', isPersonal: true, identity: 'SOCIAL_PROFILE', downgraded: true })
    expect(wrapper.find('[data-testid="blog-visibility-downgraded-notice"]').exists()).toBe(true)
    const none = await mountSelect({ modelValue: 'PRIVATE', isPersonal: true, identity: 'SOCIAL_PROFILE' })
    expect(none.find('[data-testid="blog-visibility-downgraded-notice"]').exists()).toBe(false)
  })
})
