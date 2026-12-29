import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TournamentFileBrowser from '~/components/filesharing/TournamentFileBrowser.vue'

const api = vi.hoisted(() => vi.fn())
mockNuxtImport('useApi', () => () => api)
mockNuxtImport('useFileSharingApi', () => () => ({ getFolder: vi.fn(), getDownloadUrl: vi.fn(), deleteFile: vi.fn() }))
mockNuxtImport('useNotification', () => () => ({ showSuccess: vi.fn(), showError: vi.fn() }))
mockNuxtImport('useRelativeTime', () => () => ({ relativeTime: () => '' }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))

describe('大会資料フォルダの画面作成', () => {
  beforeEach(() => {
    let created = false
    api.mockReset().mockImplementation(async (_path: string, options?: { method?: string }) => {
      if (options?.method === 'POST') {
        created = true
        return { data: { id: 4 } }
      }
      return { data: created ? [{ id: 4, name: '作成済み', fileCount: 0 }] : [] }
    })
  })
  it.each([
    { division: false, path: '/api/v1/tournaments/12/folders', scope: 'TOURNAMENT' },
    { division: true, path: '/api/v1/tournaments/12/divisions/34/folders', scope: 'TOURNAMENT_DIVISION' },
  ])('画面から入力し $scope のPOSTと一覧再取得を行う', async ({ division, path, scope }) => {
    const wrapper = await mountSuspended(TournamentFileBrowser, {
      props: { tournamentId: 12, divisions: [{ id: 34, name: '一般' }] as never, isAdmin: true },
      global: { mocks: { $t: (key: string) => key }, stubs: {
        Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /><slot name="footer" /></div>' },
        InputText: { props: ['modelValue'], emits: ['update:modelValue'], template: '<input :value="modelValue" @input="$emit(\'update:modelValue\', $event.target.value)" />' },
        Button: { props: ['label'], template: '<button type="button"><slot />{{ label }}</button>' },
      } },
    })
    await flushPromises()
    if (division) {
      await wrapper.findAll('button').find(button => button.text() === '一般')!.trigger('click')
      await flushPromises()
    }
    expect(wrapper.text()).not.toContain('作成済み')
    api.mockClear()
    await wrapper.findAll('button').find(button => button.text() === 'tournament.files.create_folder')!.trigger('click')
    await wrapper.get('input').setValue('  資料  ')
    await wrapper.findAll('button').filter(button => button.text() === 'tournament.files.create_folder').at(-1)!.trigger('click')
    await flushPromises()
    expect(api.mock.calls).toEqual([
      [path, { method: 'POST', body: { name: '資料', parentId: null, scopeType: scope } }],
      [path],
    ])
    expect(wrapper.text()).toContain('作成済み')
  })
})
