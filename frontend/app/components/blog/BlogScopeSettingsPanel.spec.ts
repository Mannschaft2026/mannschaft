import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import BlogScopeSettingsPanel from './BlogScopeSettingsPanel.vue'

// CMP-261207-0833: チーム／組織のブログ設定（掲載申請の承認不要設定）の画面本体。
// useBlogScopeSettingsApi は実装をモックせず useApi だけをモックし、URL・メソッド・送るボディ（version を含む）を検証する。

const apiMock = vi.fn()
const { notification, markIfDenied } = vi.hoisted(() => ({
  notification: { success: vi.fn(), error: vi.fn(), warn: vi.fn() },
  markIfDenied: vi.fn(),
}))

mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useApi', () => () => apiMock)
mockNuxtImport('useNotification', () => () => notification)
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied }))

const stubs = {
  LoadingBounce: true,
  ToggleSwitch: {
    props: ['modelValue', 'disabled', 'inputId'],
    emits: ['update:modelValue'],
    template: '<input type="checkbox" :checked="modelValue" :disabled="disabled" v-bind="$attrs" @change="$emit(\'update:modelValue\', $event.target.checked)" />',
  },
  Button: {
    props: ['label', 'loading', 'disabled', 'icon', 'severity', 'size'],
    emits: ['click'],
    template: '<button :disabled="disabled || loading" v-bind="$attrs" @click="$emit(\'click\', $event)">{{ label }}</button>',
  },
}

function apiError(status: number, code?: string) {
  return Object.assign(new Error(`HTTP ${status}`), {
    statusCode: status,
    data: code ? { error: { code } } : undefined,
  })
}

async function mountPanel(scopeType: 'team' | 'organization' = 'team', scopeId = 'soccer') {
  const wrapper = await mountSuspended(BlogScopeSettingsPanel, {
    props: { scopeType, scopeId },
    global: { stubs },
  })
  await flushPromises()
  return wrapper
}

describe('BlogScopeSettingsPanel（CMP-261207-0833）', () => {
  beforeEach(() => {
    apiMock.mockReset()
    notification.success.mockReset()
    notification.error.mockReset()
    notification.warn.mockReset()
    markIfDenied.mockReset()
    markIfDenied.mockImplementation((e: { statusCode?: number }) => e?.statusCode === 403 || e?.statusCode === 404)
  })

  it('チームの設定を GET し、行が無いスコープの既定値（OFF）を表示する。変更が無ければ保存ボタンは押せない', async () => {
    apiMock.mockResolvedValueOnce({ data: { publicationAutoApprove: false, version: 0 } })

    const wrapper = await mountPanel('team', 'soccer')

    expect(apiMock).toHaveBeenCalledWith('/api/v1/teams/soccer/blog/settings')
    const toggle = wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]')
    expect((toggle.element as HTMLInputElement).checked).toBe(false)
    expect(wrapper.find('[data-testid="blog-scope-settings-save-btn"]').attributes('disabled')).toBeDefined()
  })

  it('組織の設定は /organizations/{id}/blog/settings を使う', async () => {
    apiMock.mockResolvedValueOnce({ data: { publicationAutoApprove: true, version: 3 } })

    const wrapper = await mountPanel('organization', '77')

    expect(apiMock).toHaveBeenCalledWith('/api/v1/organizations/77/blog/settings')
    const toggle = wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]')
    expect((toggle.element as HTMLInputElement).checked).toBe(true)
  })

  it('ON にして保存すると、取得した version を付けて PUT し、応答の version を次の保存に使う', async () => {
    apiMock
      .mockResolvedValueOnce({ data: { publicationAutoApprove: false, version: 0 } })
      .mockResolvedValueOnce({ data: { publicationAutoApprove: true, version: 1 } })
      .mockResolvedValueOnce({ data: { publicationAutoApprove: false, version: 2 } })
    const wrapper = await mountPanel()

    await wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]').setValue(true)
    await wrapper.find('[data-testid="blog-scope-settings-save-btn"]').trigger('click')
    await flushPromises()

    expect(apiMock).toHaveBeenNthCalledWith(2, '/api/v1/teams/soccer/blog/settings', {
      method: 'PUT',
      body: { publicationAutoApprove: true, version: 0 },
    })
    expect(notification.success).toHaveBeenCalledWith('blog.scopeSettings.saved')

    await wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]').setValue(false)
    await wrapper.find('[data-testid="blog-scope-settings-save-btn"]').trigger('click')
    await flushPromises()
    expect(apiMock).toHaveBeenNthCalledWith(3, '/api/v1/teams/soccer/blog/settings', {
      method: 'PUT',
      body: { publicationAutoApprove: false, version: 1 },
    })
  })

  it('409 CMS_009（他の管理者が先に変更）は警告して最新を読み直す', async () => {
    apiMock
      .mockResolvedValueOnce({ data: { publicationAutoApprove: false, version: 0 } })
      .mockRejectedValueOnce(apiError(409, 'CMS_009'))
      .mockResolvedValueOnce({ data: { publicationAutoApprove: true, version: 1 } })
    const wrapper = await mountPanel()

    await wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]').setValue(true)
    await wrapper.find('[data-testid="blog-scope-settings-save-btn"]').trigger('click')
    await flushPromises()

    expect(notification.warn).toHaveBeenCalledWith('blog.scopeSettings.conflict')
    expect(apiMock).toHaveBeenNthCalledWith(3, '/api/v1/teams/soccer/blog/settings')
    expect(notification.error).not.toHaveBeenCalled()
    const toggle = wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]')
    expect((toggle.element as HTMLInputElement).checked).toBe(true)
  })

  it.each([403, 404])('取得が %s（権限なし・部外者）なら「見つかりません」に置き換え、トーストも設定欄も出さない', async (status) => {
    apiMock.mockRejectedValueOnce(apiError(status))

    const wrapper = await mountPanel()

    expect(markIfDenied).toHaveBeenCalledTimes(1)
    expect(notification.error).not.toHaveBeenCalled()
    expect(wrapper.find('[data-testid="blog-publication-auto-approve-toggle"]').exists()).toBe(false)
  })

  it('取得が 5xx なら失敗を通知し、再読み込みボタンを出す（権限なしに誤倒さない）', async () => {
    apiMock.mockRejectedValueOnce(apiError(500))

    const wrapper = await mountPanel()

    expect(notification.error).toHaveBeenCalledWith('blog.scopeSettings.loadError')
    expect(wrapper.find('[data-testid="blog-scope-settings-load-failed"]').exists()).toBe(true)
  })
})
