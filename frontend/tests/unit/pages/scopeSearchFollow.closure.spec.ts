import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import type { ClosureState } from '~/constants/featureGates'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import TeamSearchPage from '~/pages/teams/search.vue'
import OrgSearchPage from '~/pages/organizations/search.vue'

/**
 * 先行リリース A4-2 T5（CMP-261201-2347）: フォロー（サポーター）は範囲外機能。
 * チーム検索・組織検索の結果カードは、閉鎖中・閉鎖状態が未取得（取得失敗）のとき
 * 「サポーターになる」ボタンを出さず、フォロー API を呼ばない（AC-1・AC-4・AC-5）。開放中は従来どおり（AC-2）。
 */

const { followTeamMock, followOrganizationMock } = vi.hoisted(() => ({
  followTeamMock: vi.fn(),
  followOrganizationMock: vi.fn(),
}))

const page = { meta: { page: 0, size: 20, total: 1, totalPages: 1 } }

mockNuxtImport('useTeamApi', () => () => ({
  searchTeams: vi.fn().mockResolvedValue({
    data: [{
      id: '1', slug: 'team-a', name: 'チームA', nickname1: null, iconUrl: null, prefecture: null, city: null,
      prefectureCode: null, cityCode: null, template: 'default', memberCount: 3, supporterEnabled: true,
      teamFriendCount: 0, supporterCount: 2,
    }],
    ...page,
  }),
  followTeam: followTeamMock,
}))

mockNuxtImport('useOrganizationApi', () => () => ({
  searchOrganizations: vi.fn().mockResolvedValue({
    data: [{
      id: '1', slug: 'org-a', name: '組織A', nickname1: null, iconUrl: null, prefecture: null, city: null,
      orgType: 'OTHER', memberCount: 3, supporterEnabled: true,
    }],
    ...page,
  }),
  followOrganization: followOrganizationMock,
}))

const stubs = {
  PageHeader: true,
  SearchBar: true,
  Paginator: true,
  TeamCreateDialog: true,
  OrgCreateDialog: true,
  HelpGuideModal: true,
  Avatar: true,
  Tag: true,
  Button: {
    emits: ['click'],
    props: ['label', 'loading', 'icon'],
    template: '<button :data-icon="icon" @click="$emit(\'click\', $event)">{{ label }}</button>',
  },
}

const PAGES = [
  ['teams/search.vue', TeamSearchPage, followTeamMock],
  ['organizations/search.vue', OrgSearchPage, followOrganizationMock],
] as const

describe.each(PAGES)('%s のサポーターになるボタン（A4-2 T5）', (_name, Page, followMock) => {
  beforeEach(() => {
    followMock.mockReset()
  })

  async function mountPage(closure: ClosureState) {
    useFeatureFlagStore().closureState = closure
    const wrapper = await mountSuspended(Page, { global: { stubs } })
    await flushPromises()
    return wrapper
  }

  function supporterButtons(wrapper: Awaited<ReturnType<typeof mountPage>>) {
    // 「サポーターになる」ボタン（ハートのアイコン）。作成ボタン等と区別する。
    return wrapper.findAll('button[data-icon="pi pi-heart"]')
  }

  it.each<ClosureState>(['closed', 'unknown'])(
    'AC-1/AC-4/AC-5: 閉鎖状態 %s ではボタンを出さず、フォロー API を呼ばない',
    async (closure) => {
      const wrapper = await mountPage(closure)
      expect(wrapper.text()).toContain(_name.startsWith('teams') ? 'チームA' : '組織A')
      expect(supporterButtons(wrapper)).toHaveLength(0)
      expect(followMock).toHaveBeenCalledTimes(0)
    },
  )

  it('AC-2: 開放中は従来どおりボタンを出し、押すとフォロー API を呼ぶ', async () => {
    const wrapper = await mountPage('open')
    const buttons = supporterButtons(wrapper)
    expect(buttons).toHaveLength(1)
    await buttons[0]!.trigger('click')
    expect(followMock).toHaveBeenCalledTimes(1)
  })
})
