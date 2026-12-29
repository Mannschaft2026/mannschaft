import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import PrimeVue from 'primevue/config'
import RadioButton from 'primevue/radiobutton'
import Button from 'primevue/button'
import Checkbox from 'primevue/checkbox'
import InputText from 'primevue/inputtext'
import Select from 'primevue/select'
import { OrgShellContextKey } from '~/composables/useOrgShellContext'
import type { WizardFormState } from '~/types/announcement_broadcast'
import BroadcastStep1Audience from './BroadcastStep1Audience.vue'

// CMP-261101-2010 「チームを選ぶ」で一覧取得に成功して0件だったときだけ加盟チームへの案内を出す。
const { getTeamsInOrg, isRouteAvailable, isVisible } = vi.hoisted(() => ({
  getTeamsInOrg: vi.fn(),
  isRouteAvailable: vi.fn(() => true),
  isVisible: vi.fn(() => true),
}))
mockNuxtImport('useScopeFeatureVisibility', () => () => ({ ready: { value: true }, isVisible }))
mockNuxtImport('useRouteAvailability', () => () => ({ isRouteAvailable }))
mockNuxtImport('useOrganizationApi', () => () => ({ getTeamsInOrg }))
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useNotification', () => () => ({ error: vi.fn() }))
mockNuxtImport('useAnnouncementTemplates', () => () => ({ createTemplate: vi.fn(), saving: false }))
mockNuxtImport('useBroadcastAudience', () => () => ({
  fetchTeamGroups: async () => ({ enabled: false, groups: [], unassignedTeamCount: 0 }),
  previewAudience: vi.fn(),
}))

const empty = '[data-testid="broadcast-teams-empty"]'
const loading = '[data-testid="broadcast-teams-loading"]'
const failure = '[data-testid="broadcast-teams-error"]'
const next = '[data-testid="broadcast-step1-next"]'
let wrapper: VueWrapper | undefined

async function render(role = 'MEMBER') {
  const modelValue: WizardFormState = {
    step: 1, targetRole: 'MEMBERS_AND_ABOVE', targetMode: 'ALL',
    targetTeamIds: null, targetGroupIds: [], targetGroupRange: null, includeUnassigned: false,
    templateEmptied: false, selectedChannel: null, templateId: null, priority: 'NORMAL',
    expiresAt: null, content: {},
  }
  wrapper = mount(BroadcastStep1Audience, {
    props: {
      modelValue,
      scopeType: 'ORGANIZATION',
      scopeId: 'org-west',
      'onUpdate:modelValue': (value: WizardFormState) => { void wrapper?.setProps({ modelValue: value }) },
    },
    global: {
      plugins: [PrimeVue],
      components: { Button, RadioButton, Checkbox, InputText, Select },
      mocks: { $t: (key: string) => key },
      provide: {
        [OrgShellContextKey]: {
          effectiveViewerRole: { value: role },
        },
      },
      stubs: {
        BroadcastTemplateSelector: true,
        NuxtLink: { props: ['to'], template: '<a :href="to"><slot /></a>' },
      },
    },
  })
  await flushPromises()
  return wrapper
}

async function choose(w: VueWrapper, mode: 'TEAMS' | 'ALL') {
  const radio = w.getComponent(`[data-testid="broadcast-target-mode-${mode.toLowerCase()}"]`) as unknown as VueWrapper
  radio.vm.$emit('update:modelValue', mode)
  await flushPromises()
}

afterEach(() => {
  wrapper = undefined
  getTeamsInOrg.mockReset()
  isRouteAvailable.mockReset().mockReturnValue(true)
  isVisible.mockReset().mockReturnValue(true)
})

describe('組織の告知でチームを選ぶ', () => {
  it('0件では理由と同じ組織の所属チーム画面への導線を表示し、全件に戻すと消える', async () => {
    getTeamsInOrg.mockResolvedValue({ data: [] })
    const w = await render()
    expect(getTeamsInOrg).toHaveBeenCalledWith('org-west')
    expect(w.find(empty).exists()).toBe(false)
    await choose(w, 'TEAMS')
    expect(w.get(next).attributes('disabled')).toBeDefined()
    expect(w.get(empty).text()).toContain('announcement.teams_empty')
    // 常駐ヘッダのウィザードを維持し、遷移先をモーダルで覆わない。
    const link = w.get(`${empty} a`)
    expect(link.attributes('href')).toBe('/organizations/org-west/member-teams')
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')?.split(/\s+/)).toEqual(expect.arrayContaining(['noopener', 'noreferrer']))
    expect(link.text()).toBe('announcement.teams_open_member_teams')
    await choose(w, 'ALL')
    expect(w.find(empty).exists()).toBe(false)
    expect(w.get(next).attributes('disabled')).toBeUndefined()
  })

  it('所属チーム画面が閉鎖中なら、案内文は残しリンクを出さない', async () => {
    getTeamsInOrg.mockResolvedValue({ data: [] })
    isRouteAvailable.mockReturnValue(false)
    const w = await render()
    await choose(w, 'TEAMS')
    expect(w.get(empty).text()).toContain('announcement.teams_empty')
    expect(isRouteAvailable).toHaveBeenCalledWith('/organizations/org-west/member-teams')
    expect(w.find(`${empty} a`).exists()).toBe(false)
    expect(w.get(next).attributes('disabled')).toBeDefined()
  })

  it('組織の表示設定で所属チームが非表示なら、0件の説明だけを残す', async () => {
    getTeamsInOrg.mockResolvedValue({ data: [] })
    isVisible.mockReturnValue(false)
    const w = await render()
    await choose(w, 'TEAMS')
    expect(w.get(empty).text()).toContain('announcement.teams_empty')
    expect(isVisible).toHaveBeenCalledWith('member-teams')
    expect(w.find(`${empty} a`).exists()).toBe(false)
  })

  it('組織でのロールが未確定なら、所属チームへの導線を出さない', async () => {
    getTeamsInOrg.mockResolvedValue({ data: [] })
    const w = await render('PUBLIC')
    await choose(w, 'TEAMS')
    expect(w.get(empty).text()).toContain('announcement.teams_empty')
    expect(w.find(`${empty} a`).exists()).toBe(false)
  })

  it('切替前の組織の0件応答が遅れても新しい候補を消さない', async () => {
    let finish!: () => void
    getTeamsInOrg.mockImplementation((slug: string) => slug === 'org-west'
      ? new Promise((resolve) => { finish = () => resolve({ data: [] }) })
      : Promise.resolve({ data: [{ id: 21, name: '東チーム' }] }))
    const w = await render()
    await choose(w, 'TEAMS')
    await w.setProps({ scopeId: 'org-east' })
    await flushPromises()
    expect(getTeamsInOrg).toHaveBeenCalledWith('org-east')
    expect(w.get('label[for="team_21"]').text()).toBe('東チーム')
    finish()
    await flushPromises()
    expect(w.get('label[for="team_21"]').text()).toBe('東チーム')
    expect(w.find(empty).exists()).toBe(false)
  })

  it('取得中に0件と断定せず、応答後にチームが選べる', async () => {
    let finish!: () => void
    getTeamsInOrg.mockReturnValue(new Promise((resolve) => {
      finish = () => resolve({ data: [{ id: 17, name: '西チーム' }] })
    }))
    const w = await render()
    await choose(w, 'TEAMS')
    expect(w.find(empty).exists()).toBe(false)
    expect(w.get(next).attributes('disabled')).toBeDefined()
    expect(w.get(loading).text()).not.toBe('')
    finish()
    await flushPromises()
    expect(w.find(loading).exists()).toBe(false)
    expect(w.find(empty).exists()).toBe(false)
    expect(w.get('label[for="team_17"]').text()).toBe('西チーム')
  })

  it('取得失敗時には空の案内を出さず、エラーを表示する', async () => {
    getTeamsInOrg.mockRejectedValue(new Error('offline'))
    const w = await render()
    await choose(w, 'TEAMS')
    expect(w.find(empty).exists()).toBe(false)
    expect(w.find(loading).exists()).toBe(false)
    expect(w.get(next).attributes('disabled')).toBeDefined()
    expect(w.get(failure).text()).toContain('announcement.teams_load_failed')
  })

  it('加盟済みなら既存の候補が表示される', async () => {
    getTeamsInOrg.mockResolvedValue({ data: [{ id: 17, name: '西チーム' }] })
    const w = await render()
    await choose(w, 'TEAMS')
    expect(w.get('label[for="team_17"]').text()).toBe('西チーム')
    expect(w.find(empty).exists()).toBe(false)
    expect(w.find(failure).exists()).toBe(false)
  })
})
