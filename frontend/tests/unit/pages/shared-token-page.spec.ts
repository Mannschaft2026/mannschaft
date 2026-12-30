import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { useNuxtApp } from '#imports'
import SharedTokenPage from '~/pages/shared/[token].vue'
import type { PublicSharedFileMeta } from '~/types/filesharing'

/**
 * F05.5 (D) 公開共有ページ /shared/{token}（CMP-261127-1816 アリシゼーション ALIC-1 / ALIC-5 の根治）。
 *
 * ALIC-1: file_sharing.json の最上位にファイル名ラッパ（file_sharing）が無く、
 *   t('file_sharing.sharedPage.title') 等が全言語で生キー表示になっていた。
 *   実 vue-i18n（Nuxt 登録ロケール）で ja の訳文が出ること、生キーが残らないことを確かめる。
 * ALIC-5: 閲覧専用リンクでは access 応答が downloadDisabled=true になり（BE 側で是正）、
 *   FE はダウンロードボタンを出さず閲覧のみの案内を出す。
 */

const accessLink = vi.fn()
const requestDownloadUrl = vi.fn()
mockNuxtImport('usePublicFileShareApi', () => () => ({ accessLink, requestDownloadUrl }))
mockNuxtImport('useRoute', () => () => ({ params: { token: 'tok-abc' } }))

function meta(overrides: Partial<PublicSharedFileMeta> = {}): PublicSharedFileMeta {
  return {
    name: 'doc.pdf',
    fileSize: 1024,
    contentType: 'application/pdf',
    description: null,
    updatedAt: '2026-11-27T00:00:00Z',
    downloadDisabled: false,
    ...overrides,
  }
}

async function mountPage() {
  const wrapper = await mountSuspended(SharedTokenPage)
  await flushPromises()
  return wrapper
}

beforeEach(async () => {
  vi.clearAllMocks()
  // 訳文を ja で照合する（テスト環境のブラウザ言語検出に依存させない）
  await useNuxtApp().$i18n.setLocale('ja')
})

describe('公開共有ページ /shared/[token]', () => {
  it('ALIC-1: ja の訳文（見出し・フッター）が表示され、file_sharing.* の生キーが残らない', async () => {
    accessLink.mockResolvedValue({ data: meta() })
    const wrapper = await mountPage()
    const text = wrapper.text()
    expect(text).toContain('共有されたファイル')
    expect(text).toContain('このリンクはファイル共有機能により発行された公開リンクです。')
    expect(text).toContain('ダウンロード')
    expect(wrapper.html()).not.toContain('file_sharing.')
  })

  it('ALIC-5: downloadDisabled=true（閲覧専用リンク）ではダウンロードボタンを出さず閲覧のみの案内を出す', async () => {
    accessLink.mockResolvedValue({ data: meta({ downloadDisabled: true }) })
    const wrapper = await mountPage()
    expect(wrapper.find('[data-testid="shared-download"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('このファイルは閲覧のみで、ダウンロードはできません。')
    expect(wrapper.html()).not.toContain('file_sharing.')
  })

  it('download-url が 403（FILE_SHARING_019）なら訳文の警告を出す（生キーでない）', async () => {
    accessLink.mockResolvedValue({ data: meta() })
    requestDownloadUrl.mockRejectedValue({ response: { status: 403 } })
    const wrapper = await mountPage()
    await wrapper.find('[data-testid="shared-download"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('この共有リンクではダウンロードできません')
    expect(wrapper.html()).not.toContain('file_sharing.')
  })

  it('パスワード保護リンク（初回 403）では訳文の案内を出す', async () => {
    accessLink.mockRejectedValue({ response: { status: 403 } })
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('このファイルはパスワードで保護されています。')
    expect(wrapper.html()).not.toContain('file_sharing.')
  })

  it('存在しない・期限切れリンクのエラーも訳文で出す', async () => {
    accessLink.mockRejectedValue({ response: { status: 410 } })
    const wrapper = await mountPage()
    expect(wrapper.find('.pi-exclamation-triangle').exists()).toBe(true)
    expect(wrapper.html()).not.toContain('file_sharing.')
  })

  it('メンテナンスで開けないときは、リンクが無いとは案内しない（F10.1）', async () => {
    accessLink.mockRejectedValue({ statusCode: 503, data: { error: { code: 'ADMIN_010' } } })
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain(useNuxtApp().$i18n.t('maintenance_mode.banner.read_only'))
    expect(wrapper.text()).not.toContain(useNuxtApp().$i18n.t('file_sharing.publicLink.errors.notFound'))
  })
})
