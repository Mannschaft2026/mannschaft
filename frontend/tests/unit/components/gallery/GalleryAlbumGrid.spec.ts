/**
 * 試練 SG2（CMP-261217-2357 G2・AC-G2）: アルバム一覧の失敗表示とスコープ切替。
 *
 * red の理由（いまの main）: 失敗しても通知（トースト）と空表示を同時に出し、再試行ボタンが無い。
 * props の scopeId が変わっても取り直さない。表紙は存在しない `coverPhotoUrl` を参照している。
 *
 * 5xx の通知の扱い（Codex v3 P2）: `useApi.ts` が 5xx で集約トーストを自動で出す（唯一の表示）。
 * 共通処理を変えると全画面に波及するため抑制せず、トーストは「発生した事実」の短い通知、
 * 画面内のエラー区画は「再試行できる状態」と役割が違うものとして併存を許容する。
 * 一方、この画面は独自のトースト（showError）を追加で出さない（二重通知を避ける）。
 */
import { flushPromises } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import GalleryAlbumGrid from '~/components/gallery/GalleryAlbumGrid.vue'
import enMessages from '~/locales/en/common.json'

const { getAlbums, resolveScopeNumericId, showError, markIfDenied } = vi.hoisted(() => ({
  markIfDenied: vi.fn(),
  getAlbums: vi.fn(),
  resolveScopeNumericId: vi.fn(),
  showError: vi.fn(),
}))
mockNuxtImport('useGalleryApi', () => () => ({ getAlbums }))
mockNuxtImport('useScopeNumericId', () => () => ({ resolveScopeNumericId }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied }))
mockNuxtImport('useNotification', () => () => ({ showError, error: showError }))

const i18n = createI18n({
  legacy: false,
  locale: 'en',
  messages: { ja: {}, en: enMessages, zh: {}, ko: {}, es: {}, de: {} },
})

const ButtonStub = {
  props: ['label'],
  emits: ['click'],
  template: '<button type="button" v-bind="$attrs" @click="$emit(\'click\')">{{ label }}</button>',
}

function httpError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status,
    data: code ? { error: { code } } : undefined,
  })
}

async function mountGrid(props: { scopeType: 'TEAM' | 'ORGANIZATION'; scopeId: string } = { scopeType: 'TEAM', scopeId: 'alpha' }) {
  const wrapper = await mountSuspended(GalleryAlbumGrid, {
    props,
    global: {
      plugins: [i18n],
      stubs: { Button: ButtonStub, Dialog: true, VideoPlayer: true, LoadingBounce: true },
    },
  })
  await flushPromises()
  return wrapper
}

const RETRY = '[data-testid="gallery-load-error-retry"]'
const ERROR = '[data-testid="gallery-load-error"]'

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

describe('GalleryAlbumGrid', () => {
  beforeEach(() => {
    getAlbums.mockReset()
    resolveScopeNumericId.mockReset()
    showError.mockReset()
    markIfDenied.mockReset()
    markIfDenied.mockImplementation((e: { statusCode?: number, data?: { error?: { code?: string } } }) =>
      (e.statusCode === 403 && e.data?.error?.code !== 'FEATURE_GATE_001') || e.statusCode === 404)
    resolveScopeNumericId.mockImplementation(async (_t: string, ref: string) => (ref === 'alpha' ? 11 : 22))
  })

  it('成功: アルバムのカードを描き、表紙が解決できないので代替アイコンを使う', async () => {
    getAlbums.mockResolvedValue({ data: [{ id: 1, title: '運動会', photoCount: 3, coverPhotoId: 5 }] })
    const wrapper = await mountGrid()
    expect(getAlbums).toHaveBeenCalledWith('TEAM', 11)
    expect(wrapper.text()).toContain('運動会')
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.find('.pi-images').exists()).toBe(true)
    expect(wrapper.find(ERROR).exists()).toBe(false)
  })

  it('0 件・data 省略: 「アルバムがありません」を出し、エラー区画は出さない', async () => {
    getAlbums.mockResolvedValue({ data: [] })
    let wrapper = await mountGrid()
    expect(wrapper.text()).toContain('No albums found')
    expect(wrapper.find(ERROR).exists()).toBe(false)
    getAlbums.mockResolvedValue({})
    wrapper = await mountGrid()
    expect(wrapper.text()).toContain('No albums found')
  })

  it.each([
    ['400', httpError(400, 'COMMON_001')],
    ['403 FEATURE_GATE_001', httpError(403, 'FEATURE_GATE_001')],
    ['500', httpError(500)],
    ['ネットワーク', Object.assign(new Error('Failed to fetch'), { name: 'FetchError' })],
  ])('失敗 %s: 空表示でなくエラー区画と再試行ボタンを出し、独自トーストは出さない', async (_label, err) => {
    getAlbums.mockRejectedValue(err)
    const wrapper = await mountGrid()
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(true)
    expect(wrapper.text()).not.toContain('No albums found')
    expect(showError).not.toHaveBeenCalled()
  })

  it.each([
    ['一覧が通常の 403', httpError(403, 'COMMON_003'), 'list'],
    ['一覧が 404', httpError(404), 'list'],
    ['ID 解決が通常の 403', httpError(403, 'COMMON_003'), 'resolve'],
    ['ID 解決が 404', httpError(404), 'resolve'],
  ])('%s: ScopeNotFound に渡し、エラー区画も空表示も独自トーストも出さない', async (_label, err, where) => {
    if (where === 'list') getAlbums.mockRejectedValue(err)
    else resolveScopeNumericId.mockRejectedValue(err)
    const wrapper = await mountGrid()
    expect(markIfDenied).toHaveBeenCalledWith(err)
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(showError).not.toHaveBeenCalled()
  })

  it('古い要求の 403 は先に捨て、markIfDenied に渡さない', async () => {
    const old = deferred<{ data: unknown[] }>()
    getAlbums.mockReturnValueOnce(old.promise)
    const wrapper = await mountGrid()
    getAlbums.mockResolvedValueOnce({ data: [] })
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    old.reject(httpError(403, 'COMMON_003'))
    await flushPromises()
    expect(markIfDenied).not.toHaveBeenCalled()
  })

  it('古い ID の解決が遅れて成功しても、getAlbums を呼ばない', async () => {
    const oldResolve = deferred<number>()
    resolveScopeNumericId.mockReturnValueOnce(oldResolve.promise)
    const wrapper = await mountGrid()
    getAlbums.mockResolvedValueOnce({ data: [] })
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    expect(getAlbums).toHaveBeenCalledTimes(1)
    oldResolve.resolve(11)
    await flushPromises()
    expect(getAlbums).toHaveBeenCalledTimes(1)
    expect(getAlbums).toHaveBeenLastCalledWith('TEAM', 22)
  })

  it('ID 解決の失敗: エラー区画と再試行ボタンを出し、一覧 API は呼ばない', async () => {
    resolveScopeNumericId.mockRejectedValue(new Error('numericId is unavailable'))
    const wrapper = await mountGrid()
    expect(getAlbums).not.toHaveBeenCalled()
    expect(wrapper.find(ERROR).exists()).toBe(true)
    expect(wrapper.find(RETRY).exists()).toBe(true)
    expect(wrapper.text()).not.toContain('No albums found')
  })

  it.each([
    ['403 FEATURE_GATE_001', httpError(403, 'FEATURE_GATE_001')],
    ['500', httpError(500)],
  ])('再試行 %s: 押すと取り直し、成功したらカードを描いてエラー区画を消す', async (_label, err) => {
    getAlbums.mockRejectedValueOnce(err)
    const wrapper = await mountGrid()
    getAlbums.mockResolvedValueOnce({ data: [{ id: 2, title: '遠足', photoCount: 1 }] })
    await wrapper.find(RETRY).trigger('click')
    await flushPromises()
    expect(getAlbums).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('遠足')
    expect(wrapper.find(ERROR).exists()).toBe(false)
  })

  it('スコープ切替: 取り直し、旧カードは即時に消える', async () => {
    getAlbums.mockResolvedValueOnce({ data: [{ id: 1, title: '旧', photoCount: 1 }] })
    const wrapper = await mountGrid()
    expect(wrapper.text()).toContain('旧')
    const next = deferred<{ data: unknown[] }>()
    getAlbums.mockReturnValueOnce(next.promise)
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    expect(getAlbums).toHaveBeenLastCalledWith('TEAM', 22)
    expect(wrapper.text()).not.toContain('旧')
    next.resolve({ data: [{ id: 9, title: '新', photoCount: 0 }] })
    await flushPromises()
    expect(wrapper.text()).toContain('新')
  })

  it('スコープ切替: 遅れて届いた旧要求の成功は反映しない', async () => {
    const old = deferred<{ data: unknown[] }>()
    getAlbums.mockReturnValueOnce(old.promise)
    const wrapper = await mountGrid()
    getAlbums.mockResolvedValueOnce({ data: [{ id: 9, title: '新', photoCount: 0 }] })
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    old.resolve({ data: [{ id: 1, title: '旧', photoCount: 1 }] })
    await flushPromises()
    expect(wrapper.text()).toContain('新')
    expect(wrapper.text()).not.toContain('旧')
  })

  it('スコープ切替: 遅れて届いた旧要求の失敗はエラー区画を出さない', async () => {
    const old = deferred<{ data: unknown[] }>()
    getAlbums.mockReturnValueOnce(old.promise)
    const wrapper = await mountGrid()
    getAlbums.mockResolvedValueOnce({ data: [{ id: 9, title: '新', photoCount: 0 }] })
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    old.reject(httpError(500))
    await flushPromises()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.text()).toContain('新')
  })

  it('スコープ切替: 旧スコープの ID 解決が遅れて失敗しても反映しない', async () => {
    const oldResolve = deferred<number>()
    resolveScopeNumericId.mockReturnValueOnce(oldResolve.promise)
    const wrapper = await mountGrid()
    getAlbums.mockResolvedValueOnce({ data: [{ id: 9, title: '新', photoCount: 0 }] })
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    oldResolve.reject(new Error('numericId is unavailable'))
    await flushPromises()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.text()).toContain('新')
  })

  it('スコープ切替: 失敗表示中に切り替えると、エラー区画は消えて新しい結果になる', async () => {
    getAlbums.mockRejectedValueOnce(httpError(403, 'FEATURE_GATE_001'))
    const wrapper = await mountGrid()
    expect(wrapper.find(ERROR).exists()).toBe(true)
    getAlbums.mockResolvedValueOnce({ data: [{ id: 9, title: '新', photoCount: 0 }] })
    await wrapper.setProps({ scopeId: 'beta' })
    await flushPromises()
    expect(wrapper.find(ERROR).exists()).toBe(false)
    expect(wrapper.text()).toContain('新')
  })
})
