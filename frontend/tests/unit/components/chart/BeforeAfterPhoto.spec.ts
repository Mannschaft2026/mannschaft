import { beforeEach, describe, it, expect } from 'vitest'
import { useNuxtApp } from '#imports'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import BeforeAfterPhoto from '~/components/chart/BeforeAfterPhoto.vue'
import type { ChartPhoto } from '~/types/chart'

/**
 * CMP-261204-1816 AC-7・AC-13: 写真は BE の ChartPhotoResponse（signedUrl / note）で描く。
 * 旧実装は photoUrl / caption（BE に無い）を読んでいたため src が空になっていた。
 */
const PHOTOS: ChartPhoto[] = [
  { id: 1, photoType: 'BEFORE', signedUrl: 'https://cdn.example.test/before.png', note: '施術前' },
  { id: 2, photoType: 'AFTER', signedUrl: 'https://cdn.example.test/after.png' },
  { id: 3, photoType: 'DURING', signedUrl: 'https://cdn.example.test/during.png' },
]

beforeEach(async () => {
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('BeforeAfterPhoto — BE 形式の写真', () => {
  it('AC-7: img の src は signedUrl、alt は note（無ければ種別名）', async () => {
    const wrapper = await mountSuspended(BeforeAfterPhoto, { props: { photos: PHOTOS, canUpload: true } })
    const before = wrapper.get('[data-testid="chart-photo-1"]')
    expect(before.attributes('src')).toBe('https://cdn.example.test/before.png')
    expect(before.attributes('alt')).toBe('施術前')
    const after = wrapper.get('[data-testid="chart-photo-2"]')
    expect(after.attributes('src')).toBe('https://cdn.example.test/after.png')
    expect(after.attributes('alt')).toBe('アフター')
  })

  it('AC-7: ファイルを選ぶと種別（BEFORE / AFTER）付きで通知する', async () => {
    const wrapper = await mountSuspended(BeforeAfterPhoto, { props: { photos: [], canUpload: true } })
    const input = wrapper.get('[data-testid="chart-photo-input-BEFORE"]')
    const file = new File(['x'], 'a.png', { type: 'image/png' })
    Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
    await input.trigger('change')
    expect(wrapper.emitted('upload')).toEqual([[file, 'BEFORE']])
  })

  it('AC-13: 追加の権限が無ければ写真追加の入口を出さない（写真自体は見える）', async () => {
    const wrapper = await mountSuspended(BeforeAfterPhoto, { props: { photos: PHOTOS, canUpload: false } })
    expect(wrapper.find('[data-testid="chart-photo-input-BEFORE"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="chart-photo-input-AFTER"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="chart-photo-1"]').exists()).toBe(true)
  })

  it('F10.9: 代理（サポート閲覧）中で signedUrl が無い写真は画像を出さず非表示の案内を出す', async () => {
    const hidden: ChartPhoto[] = [{ id: 9, photoType: 'BEFORE', signedUrl: undefined }]
    const wrapper = await mountSuspended(BeforeAfterPhoto, { props: { photos: hidden, canUpload: false } })
    expect(wrapper.find('[data-testid="chart-photo-9"]').exists()).toBe(false)
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.get('[data-testid="chart-photo-hidden-9"]').text()).toBe(
      useNuxtApp().$i18n.t('supportAccess.photoHidden'),
    )
  })
})
