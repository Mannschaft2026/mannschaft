// @vitest-environment happy-dom
/**
 * CMP-261126-2258（MC-261201-1917 (a)）: 回覧の下書きは作成者本人と管理権限者（DEPUTY_ADMIN 以上）だけが見られる。
 *
 * 管理権限のない非著者が他人の下書き（または他テナントの回覧）を詳細で開くと、BE は不在と同一の 404 を返す。
 * これまで非あて先は 403 で友好的な案内を出していたが、404 は「読み込みに失敗しました」のトーストだけで
 * モーダルが空のまま残っていた。404 でも「見つからないか閲覧できません」を本文に出すことを固定する。
 *
 * - AC-11: 他人の下書きが 404 になる画面（回覧詳細モーダル）の回帰防止
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, ref } from 'vue'
import { flushPromises, mount } from '@vue/test-utils'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import CirculationDetailModal from './CirculationDetailModal.vue'
import jaCirculation from '~/locales/ja/circulation.json'

const mocks = vi.hoisted(() => ({
  getScopedCirculation: vi.fn(),
  showError: vi.fn(),
}))

mockNuxtImport('useCirculationApi', () => () => ({
  getScopedCirculation: mocks.getScopedCirculation,
  getRecipients: vi.fn().mockResolvedValue({ data: [] }),
  getComments: vi.fn().mockResolvedValue({ data: [] }),
  createComment: vi.fn(),
  getAttachments: vi.fn().mockResolvedValue({ data: [] }),
  stampDocument: vi.fn(),
}))
mockNuxtImport('useOrganizationApi', () => () => ({ getMembers: vi.fn() }))
mockNuxtImport('useSealApi', () => () => ({ getSeals: vi.fn().mockResolvedValue({ data: [] }) }))
mockNuxtImport('useNotification', () => () => ({ showError: mocks.showError, showSuccess: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useAuthStore', () => () => ({ currentUser: { id: 9 } }))
vi.mock('~/composables/team/useTeamMembers', () => ({
  useTeamMembers: () => ({ getMembers: vi.fn().mockResolvedValue({ data: [] }), loading: ref(false) }),
}))

const DialogStub = defineComponent({
  props: { visible: { type: Boolean, default: false } },
  template: '<div v-if="visible" data-testid="dialog-root"><slot /></div>',
})
const ButtonStub = defineComponent({
  props: { label: { type: String, default: '' } },
  emits: ['click'],
  template: '<button @click="$emit(\'click\')">{{ label }}</button>',
})

function mountModal() {
  return mount(CirculationDetailModal, {
    props: { documentId: 55, scopeType: 'team', scopeId: '5', scopeSlug: 'team-a', visible: true },
    global: {
      plugins: [
        createI18n({
          legacy: false,
          locale: 'ja',
          missingWarn: false,
          fallbackWarn: false,
          messages: { ja: jaCirculation, en: {}, zh: {}, ko: {}, es: {}, de: {} },
        }),
      ],
      stubs: { Dialog: DialogStub, Button: ButtonStub, LoadingBounce: true },
    },
  })
}

beforeEach(() => vi.clearAllMocks())
afterEach(() => vi.clearAllMocks())

describe('回覧詳細モーダル: 他人の下書き・他テナントの回覧（BE は不在と同一の 404）', () => {
  it('404 のとき、見つからない／閲覧できない旨を本文に表示し、取得失敗トーストは出さない', async () => {
    mocks.getScopedCirculation.mockRejectedValue({ statusCode: 404, response: { status: 404 } })

    const wrapper = mountModal()
    await flushPromises()

    const notFound = wrapper.find('[data-testid="circulation-detail-not-found"]')
    expect(notFound.exists()).toBe(true)
    expect(notFound.text()).toContain('下書きは作成者と管理者のみ')
    expect(mocks.showError).not.toHaveBeenCalled()
  })

  it('閲覧不可を 403 で返す分岐は持たない: 403 は想定外の失敗として取得失敗トーストを出す（CMP-261206-0222）', async () => {
    // BE は読めない回覧（非あて先を含む）を不在と同一の 404 で返すため、403 専用の案内は廃止した。
    mocks.getScopedCirculation.mockRejectedValue({ statusCode: 403, response: { status: 403 } })

    const wrapper = mountModal()
    await flushPromises()

    expect(wrapper.find('[data-testid="circulation-detail-not-found"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('閲覧権限がありません')
    expect(mocks.showError).toHaveBeenCalled()
  })

  it('それ以外の失敗（500）は取得失敗のトーストを出す（握りつぶさない）', async () => {
    mocks.getScopedCirculation.mockRejectedValue({ statusCode: 500, response: { status: 500 } })

    mountModal()
    await flushPromises()

    expect(mocks.showError).toHaveBeenCalled()
  })
})
