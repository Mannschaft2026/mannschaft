// CMP-261207-0832: チーム・組織の記事を直接作れるのはスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）だけ
// （BE は MEMBER・MANAGE_CONTENT の無い DEPUTY_ADMIN を 403）。「投稿先」には個人と、自分がスコープ管理者のチーム・組織だけを並べる。
// DEPUTY_ADMIN の MANAGE_CONTENT は所属一覧に無いため、既存の /me/permissions で確かめる。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'
import BlogCreateDialog from './BlogCreateDialog.vue'

const external = vi.hoisted(() => ({ api: vi.fn() }))
mockNuxtImport('useApi', () => () => external.api)

const SelectStub = defineComponent({
  name: 'Select',
  props: { options: { type: Array, default: () => [] }, modelValue: { type: Object, default: null } },
  setup(props) {
    return () => h('ul', { 'data-testid': 'scope-options' },
      (props.options as Array<{ label: string }>).map(o => h('li', o.label)))
  },
})
const stubs = {
  Dialog: { props: ['visible', 'header'], template: '<div><slot /><slot name="footer" /></div>' },
  Select: SelectStub,
  InputText: true,
  Button: true,
}

/** /me/permissions の応答。MANAGE_CONTENT を持つ DEPUTY_ADMIN のスコープだけ permissions に入れる。 */
const PERMISSIONS: Record<string, string[] | Error> = {
  '/api/v1/teams/2/me/permissions': ['MANAGE_CONTENT'],
  '/api/v1/teams/7/me/permissions': ['MANAGE_MEMBERS'],
  '/api/v1/teams/8/me/permissions': new Error('HTTP 500'),
  '/api/v1/organizations/9/me/permissions': ['MANAGE_CONTENT'],
  '/api/v1/organizations/10/me/permissions': [],
}

beforeEach(() => {
  external.api.mockReset()
  external.api.mockImplementation(async (path: string) => {
    const p = PERMISSIONS[path]
    if (p === undefined) throw new Error(`unexpected ${path}`)
    if (p instanceof Error) throw p
    return { data: { roleName: 'DEPUTY_ADMIN', permissions: p } }
  })
})

describe('BlogCreateDialog 投稿先の選択肢', () => {
  it('ADMIN と MANAGE_CONTENT を持つ DEPUTY_ADMIN のスコープだけを並べる（MEMBER・SUPPORTER・権限の無い DEPUTY は出さない）', async () => {
    const teamStore = useTeamStore()
    teamStore.myTeams = [
      { id: 1, name: '管理チーム', role: 'ADMIN' },
      { id: 2, name: '副管理チーム', role: 'DEPUTY_ADMIN' },
      { id: 7, name: '権限なし副管理チーム', role: 'DEPUTY_ADMIN' },
      { id: 8, name: '取得失敗チーム', role: 'DEPUTY_ADMIN' },
      { id: 3, name: '所属チーム', role: 'MEMBER' },
      { id: 4, name: '応援チーム', role: 'SUPPORTER' },
    ] as never
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [
      { id: 5, name: '管理組織', role: 'ADMIN' },
      { id: 9, name: '副管理組織', role: 'DEPUTY_ADMIN' },
      { id: 10, name: '権限なし副管理組織', role: 'DEPUTY_ADMIN' },
      { id: 6, name: '所属組織', role: 'MEMBER' },
    ] as never

    const wrapper = await mountSuspended(BlogCreateDialog, { props: { visible: true }, global: { stubs } })
    await flushPromises()

    const labels = wrapper.get('[data-testid="scope-options"]').findAll('li').map(li => li.text())
    expect(labels).toEqual(['個人', 'チーム: 管理チーム', 'チーム: 副管理チーム', '組織: 管理組織', '組織: 副管理組織'])
    // ADMIN・MEMBER・SUPPORTER のスコープには権限を問い合わせない
    const asked = external.api.mock.calls.map(c => c[0])
    expect(asked).not.toContain('/api/v1/teams/1/me/permissions')
    expect(asked).not.toContain('/api/v1/teams/3/me/permissions')
    expect(asked).not.toContain('/api/v1/organizations/5/me/permissions')
  })
})
