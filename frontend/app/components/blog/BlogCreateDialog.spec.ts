// CMP-261207-0832: チーム・組織の記事を直接作れるのはスコープ管理者（ADMIN、MANAGE_CONTENT を持つ DEPUTY_ADMIN）だけ
// （BE は MEMBER・MANAGE_CONTENT の無い DEPUTY_ADMIN を 403）。「投稿先」には個人と、自分がスコープ管理者のチーム・組織だけを並べる。
// DEPUTY_ADMIN の MANAGE_CONTENT は所属一覧に無いため、既存の /me/permissions で確かめる。
// /me/permissions は BE 上 `/{slug}/me/permissions` で、slug でしか解決できない（数値 ID だと 404 TEAM_001 / ORG_001）。
// モックも実 API と同じく slug の URL だけに応答し、数値 ID の URL は 404 にする（CMP-261210-2021）。
import { beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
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

/** /me/permissions の応答（slug の URL だけ）。MANAGE_CONTENT を持つ DEPUTY_ADMIN のスコープだけ permissions に入れる。 */
const PERMISSIONS: Record<string, string[] | Error> = {
  '/api/v1/teams/deputy-team/me/permissions': ['MANAGE_CONTENT'],
  '/api/v1/teams/no-perm-deputy-team/me/permissions': ['MANAGE_MEMBERS'],
  '/api/v1/teams/broken-team/me/permissions': new Error('HTTP 500'),
  '/api/v1/organizations/deputy-org/me/permissions': ['MANAGE_CONTENT'],
  '/api/v1/organizations/no-perm-deputy-org/me/permissions': [],
}

/** 実 API と同じく、slug 以外（数値 ID など）の /me/permissions は 404 で返す。 */
function notFound(path: string) {
  return Object.assign(new Error(`404 ${path}`), { statusCode: 404, data: { error: { code: 'TEAM_001' } } })
}

// 文言を日本語で確かめるため、表示言語を固定する
beforeAll(async () => {
  await useNuxtApp().$i18n.setLocale('ja')
})

beforeEach(() => {
  external.api.mockReset()
  external.api.mockImplementation(async (path: string) => {
    const p = PERMISSIONS[path]
    if (p === undefined) throw notFound(path)
    if (p instanceof Error) throw p
    return { data: { roleName: 'DEPUTY_ADMIN', permissions: p } }
  })
})

describe('BlogCreateDialog 投稿先の選択肢', () => {
  it('ADMIN と MANAGE_CONTENT を持つ DEPUTY_ADMIN のスコープだけを並べる（MEMBER・SUPPORTER・権限の無い DEPUTY は出さない）', async () => {
    const teamStore = useTeamStore()
    teamStore.myTeams = [
      { id: 1, slug: 'admin-team', name: '管理チーム', role: 'ADMIN' },
      { id: 2, slug: 'deputy-team', name: '副管理チーム', role: 'DEPUTY_ADMIN' },
      { id: 7, slug: 'no-perm-deputy-team', name: '権限なし副管理チーム', role: 'DEPUTY_ADMIN' },
      { id: 8, slug: 'broken-team', name: '取得失敗チーム', role: 'DEPUTY_ADMIN' },
      { id: 3, slug: 'member-team', name: '所属チーム', role: 'MEMBER' },
      { id: 4, slug: 'supporter-team', name: '応援チーム', role: 'SUPPORTER' },
    ] as never
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [
      { id: 5, slug: 'admin-org', name: '管理組織', role: 'ADMIN' },
      { id: 9, slug: 'deputy-org', name: '副管理組織', role: 'DEPUTY_ADMIN' },
      { id: 10, slug: 'no-perm-deputy-org', name: '権限なし副管理組織', role: 'DEPUTY_ADMIN' },
      { id: 6, slug: 'member-org', name: '所属組織', role: 'MEMBER' },
    ] as never

    const wrapper = await mountSuspended(BlogCreateDialog, { props: { visible: true }, global: { stubs } })
    await flushPromises()

    const labels = wrapper.get('[data-testid="scope-options"]').findAll('li').map(li => li.text())
    expect(labels).toEqual(['個人', 'チーム: 管理チーム', 'チーム: 副管理チーム', '組織: 管理組織', '組織: 副管理組織'])
    // DEPUTY_ADMIN のスコープだけ、slug で権限を問い合わせる（ADMIN・MEMBER・SUPPORTER には問い合わせない）
    const asked = external.api.mock.calls.map(c => c[0]).sort()
    expect(asked).toEqual([
      '/api/v1/organizations/deputy-org/me/permissions',
      '/api/v1/organizations/no-perm-deputy-org/me/permissions',
      '/api/v1/teams/broken-team/me/permissions',
      '/api/v1/teams/deputy-team/me/permissions',
      '/api/v1/teams/no-perm-deputy-team/me/permissions',
    ])
  })

  it('slug の無い DEPUTY_ADMIN のスコープは権限を確かめられないため問い合わせず、並べない（数値 ID で代用しない）', async () => {
    const teamStore = useTeamStore()
    teamStore.myTeams = [{ id: 2, name: 'slug 欠落チーム', role: 'DEPUTY_ADMIN' }] as never
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [] as never

    const wrapper = await mountSuspended(BlogCreateDialog, { props: { visible: true }, global: { stubs } })
    await flushPromises()

    const labels = wrapper.get('[data-testid="scope-options"]').findAll('li').map(li => li.text())
    expect(labels).toEqual(['個人'])
    expect(external.api).not.toHaveBeenCalled()
  })
})
