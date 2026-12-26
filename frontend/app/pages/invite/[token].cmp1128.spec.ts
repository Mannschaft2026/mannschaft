import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import InvitePage from './[token].vue'
import type { components } from '~/types/generated'

/**
 * CMP-261010-1128 AC-1128-37（FE 試練）: 招待の着地。参加（POST /invite/{token}/join）の後は、プレビュー応答の
 * `targetSlug`（PR-1 で追加。valid と同じ判定が true のときだけ slug、false なら null）のページへ遷移する。
 *   TEAM → `/teams/{targetSlug}`、ORGANIZATION → `/organizations/{targetSlug}`。MEMBER 招待も同じ。
 *   targetSlug が null・未設定なら従来どおり `/dashboard`（既存の [token].spec.ts の期待値）。
 * slug は URL のパス区切りとして encodeURIComponent してから組み立てる。
 * マウント流儀は同階層の [token].spec.ts に合わせる。
 */
const mocks = vi.hoisted(() => ({
  api: vi.fn(),
  navigate: vi.fn(),
  error: vi.fn(),
  success: vi.fn(),
  auth: { isAuthenticated: true, loadFromStorage: vi.fn() },
}))
mockNuxtImport('useRoute', () => () => ({ params: { token: 'abc-123' }, fullPath: '/invite/abc-123' }))
mockNuxtImport('useApi', () => () => mocks.api)
mockNuxtImport('useAuthStore', () => () => mocks.auth)
mockNuxtImport('navigateTo', () => mocks.navigate)
mockNuxtImport('useNotification', () => () => ({ success: mocks.success }))
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: mocks.error }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key, te: () => true }))

const options = {
  global: {
    stubs: {
      SectionCard: { template: '<section><slot /></section>' },
      Avatar: { props: ['label'], template: '<span>{{ label }}</span>' },
      Tag: { props: ['value'], template: '<span>{{ value }}</span>' },
      Button: { props: ['label'], template: '<button>{{ label }}</button>' },
      PageLoading: true,
      InviteFolderPicker: { name: 'InviteFolderPicker', props: ['scopeType', 'modelValue'], template: '<div />' },
      DashboardErrorState: { name: 'DashboardErrorState', props: ['error'], template: '<div />' },
    },
  },
}

type Preview = components['schemas']['InvitePreviewResponse']
function respond(preview: Preview) {
  mocks.api.mockImplementation(async (url: string) => {
    if (url === '/api/v1/invite/abc-123') return { data: preview }
    if (url === '/api/v1/invite/abc-123/join') return { data: null }
    throw new Error(`unexpected ${url}`)
  })
}
async function join() {
  const wrapper = await mountSuspended(InvitePage, options)
  await flushPromises()
  await wrapper.find('[data-testid="invite-join-button"]').trigger('click')
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.auth.isAuthenticated = true
  mocks.api.mockReset()
})

describe('AC-1128-37: 参加後は targetSlug のページへ着地する', () => {
  it.each([
    ['TEAM', 'SUPPORTER', 'hidden-club', '/teams/hidden-club'],
    ['TEAM', 'MEMBER', 'hidden-club', '/teams/hidden-club'],
    ['ORGANIZATION', 'SUPPORTER', 'hidden-org', '/organizations/hidden-org'],
    ['ORGANIZATION', 'MEMBER', 'hidden-org', '/organizations/hidden-org'],
  ])('%s・%s 招待: /dashboard ではなく対象のページへ遷移する', async (targetType, roleName, targetSlug, expected) => {
    respond({ targetName: '参加先', targetType, roleName, valid: true, targetSlug })
    await join()

    expect(mocks.api).toHaveBeenCalledWith('/api/v1/invite/abc-123/join', expect.objectContaining({ method: 'POST' }))
    expect(mocks.navigate).toHaveBeenCalledTimes(1)
    expect(mocks.navigate).toHaveBeenCalledWith(expected)
    expect(mocks.navigate).not.toHaveBeenCalledWith('/dashboard')
  })

  it('slug はパスの区切りとしてエンコードしてから組み立てる', async () => {
    respond({ targetName: '参加先', targetType: 'TEAM', roleName: 'SUPPORTER', valid: true, targetSlug: 'a/b?c' })
    await join()

    expect(mocks.navigate).toHaveBeenCalledWith(`/teams/${encodeURIComponent('a/b?c')}`)
  })

  it('targetSlug が null なら /dashboard（対照: 同じプレビューに slug があれば対象のページ）', async () => {
    respond({ targetName: '参加先', targetType: 'TEAM', roleName: 'SUPPORTER', valid: true, targetSlug: null as unknown as string })
    await join()
    expect(mocks.navigate).toHaveBeenLastCalledWith('/dashboard')

    vi.clearAllMocks()
    respond({ targetName: '参加先', targetType: 'TEAM', roleName: 'SUPPORTER', valid: true, targetSlug: 'hidden-club' })
    await join()
    expect(mocks.navigate).toHaveBeenLastCalledWith('/teams/hidden-club')
  })
})
