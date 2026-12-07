// CMP-261207-0832: チーム・組織の記事を直接作れるのはスコープ管理者だけ（BE は MEMBER を 403）。
// 「投稿先」には個人と、自分が ADMIN / DEPUTY_ADMIN のチーム・組織だけを並べる。
import { describe, expect, it } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h } from 'vue'
import BlogCreateDialog from './BlogCreateDialog.vue'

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

describe('BlogCreateDialog 投稿先の選択肢', () => {
  it('自分が ADMIN / DEPUTY_ADMIN のチーム・組織だけを並べ、MEMBER・SUPPORTER のスコープは出さない', async () => {
    const teamStore = useTeamStore()
    teamStore.myTeams = [
      { id: 1, name: '管理チーム', role: 'ADMIN' },
      { id: 2, name: '副管理チーム', role: 'DEPUTY_ADMIN' },
      { id: 3, name: '所属チーム', role: 'MEMBER' },
      { id: 4, name: '応援チーム', role: 'SUPPORTER' },
    ] as never
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [
      { id: 5, name: '管理組織', role: 'ADMIN' },
      { id: 6, name: '所属組織', role: 'MEMBER' },
    ] as never

    const wrapper = await mountSuspended(BlogCreateDialog, { props: { visible: true }, global: { stubs } })
    await flushPromises()

    const labels = wrapper.get('[data-testid="scope-options"]').findAll('li').map(li => li.text())
    expect(labels).toEqual(['個人', 'チーム: 管理チーム', 'チーム: 副管理チーム', '組織: 管理組織'])
  })
})
