// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest'
import { defineComponent } from 'vue'
import { mount } from '@vue/test-utils'
import BeforeAfterPhoto from './BeforeAfterPhoto.vue'
import type { ChartPhoto } from '~/types/chart'

const Button = defineComponent({ template: '<button><slot /></button>' })

const signedPhoto = {
  id: 1,
  chartId: 10,
  photoType: 'BEFORE',
  signedUrl: 'https://storage.example.test/chart.jpg?signature=trusted',
  signedUrlExpiresAt: '2026-12-05T12:15:00Z',
  caption: null,
  sortOrder: 0,
  createdAt: '2026-12-05T12:00:00Z',
} satisfies ChartPhoto

describe('BeforeAfterPhoto', () => {
  it('署名付きURLがある写真だけを表示し、旧photoUrlへフォールバックしない', () => {
    const rawUrlOnly = {
      ...signedPhoto,
      id: 2,
      signedUrl: null,
      photoUrl: 'https://public.example.test/should-not-render.jpg',
    } as unknown as ChartPhoto
    const wrapper = mount(BeforeAfterPhoto, {
      props: { chartId: 10, photos: [signedPhoto, rawUrlOnly] },
      global: { stubs: { Button } },
    })

    const images = wrapper.findAll('img')
    expect(images).toHaveLength(1)
    expect(images[0].attributes('src')).toBe(signedPhoto.signedUrl)
    expect(wrapper.html()).not.toContain('should-not-render.jpg')
  })
})
