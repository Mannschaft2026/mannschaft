// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { createI18n } from 'vue-i18n'
import MemberTable from './MemberTable.vue'
import en from '~/locales/en/common.json'
import ja from '~/locales/ja/common.json'
import zh from '~/locales/zh/common.json'
import ko from '~/locales/ko/common.json'
import es from '~/locales/es/common.json'
import de from '~/locales/de/common.json'

// CMP-261124-0159 AC-0159-60d: メンバー画面のロール変更。管理者には出る・権限なしには出ない・メンバー限定では SUPPORTER/GUEST を候補から外す。
const messages = { ja, en, zh, ko, es, de }
const mocks = vi.hoisted(() => ({ api: vi.fn(), success: vi.fn(), error: vi.fn() }))
vi.mock('~/composables/useApi', () => ({ useApi: () => mocks.api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => mocks }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: (v: string) => v }) }))
vi.mock('~/composables/useMemberProfileApi', () => ({ useMemberProfileApi: () => ({}) }))
vi.mock('~/composables/returnStayPlan/useReturnStayPlanApi', () => ({ useReturnStayPlanTeamApi: () => ({ fetchForMembers: vi.fn().mockResolvedValue([]) }) }))

// import した JSON は vite の i18n 変換で AST 化されるため、期待文言は生ファイルから読む。
const rawEn = JSON.parse(readFileSync(resolve('app/locales/en/common.json'), 'utf-8')) as Record<string, unknown>
const t = (key: string) => key.split('.').reduce<unknown>((o, k) => (o as Record<string, unknown>)[k], rawEn) as string

const Table = defineComponent({
  props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    return () => h('div', slots.default?.().flatMap(column => props.value.map((data) => {
      const children = column.children as { body?: (scope: { data: unknown }) => ReturnType<typeof h>[] } | null
      return children?.body?.({ data })
    })))
  },
})

async function mountTable(over: Record<string, unknown> = {}) {
  mocks.api.mockImplementation(async (url: string, opts?: { method?: string }) => {
    if (opts?.method === 'PATCH') return undefined
    return { data: [{ userId: 7, displayName: 'A', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01' }, { userId: 1, displayName: 'Boss', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01' }], meta: { page: 0, size: 20, total: 2, totalPages: 1 } }
  })
  const wrapper = mount(MemberTable, {
    props: { scopeType: 'team', scopeId: 'team-a', canChangeRole: true, canRemove: false, ...over },
    global: {
      plugins: [createI18n({ legacy: false, locale: 'en', messages: structuredClone(messages) as never })],
      stubs: {
        DataTable: Table, Column: true, RoleBadge: true, Button: true, Dialog: true, MemberProfileDetailDialog: true,
        Select: {
          props: ['options', 'modelValue'],
          emits: ['update:modelValue'],
          template: '<select :value="modelValue" @change="$emit(\'update:modelValue\', Number($event.target.value))"><option v-for="o in options" :key="o.value" :value="o.value">{{ o.label }}</option></select>',
        },
      },
    },
  })
  await flushPromises()
  return wrapper
}

describe('メンバー表のロール変更（AC-0159-60d）', () => {
  beforeEach(() => { vi.clearAllMocks() })

  it('権限のある管理者には出て、ADMIN の行には出ない', async () => {
    const wrapper = await mountTable()
    expect(wrapper.find('[data-testid="member-role-select-7"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="member-role-select-1"]').exists()).toBe(false)
  })

  it('権限なしには出ない', async () => {
    const wrapper = await mountTable({ canChangeRole: false })
    expect(wrapper.find('[data-testid="member-role-select-7"]').exists()).toBe(false)
  })

  it('公開側のチームでは SUPPORTER・GUEST も候補に出る', async () => {
    const wrapper = await mountTable()
    const labels = wrapper.find('[data-testid="member-role-select-7"]').findAll('option').map(o => o.text())
    expect(labels).toContain(t('role.SUPPORTER'))
    expect(labels).toContain(t('role.GUEST'))
  })

  it('メンバー限定では SUPPORTER・GUEST が候補から外れる', async () => {
    const wrapper = await mountTable({ membersOnly: true })
    const labels = wrapper.find('[data-testid="member-role-select-7"]').findAll('option').map(o => o.text())
    expect(labels).toContain(t('role.MEMBER'))
    expect(labels).not.toContain(t('role.SUPPORTER'))
    expect(labels).not.toContain(t('role.GUEST'))
  })

  it('選ぶと既存の PATCH /members/{userId}/role を送る', async () => {
    const wrapper = await mountTable()
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('3')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/teams/team-a/members/7/role', { method: 'PATCH', body: { roleId: 3 } })
  })

  it('API 直叩きで 403 TEAM_073 が返れば BE の文言をトーストに出す', async () => {
    const wrapper = await mountTable()
    mocks.api.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'TEAM_073', message: 'メンバー限定のチームにはサポーターを追加できません' } } })
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('5')
    await flushPromises()
    expect(mocks.error).toHaveBeenCalledWith('メンバー限定のチームにはサポーターを追加できません')
  })
})
