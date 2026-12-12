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
    return { data: [{ userId: 7, displayName: 'A', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01' }, { userId: 1, displayName: 'Boss', avatarUrl: null, roleName: 'ADMIN', joinedAt: '2026-01-01' }, { userId: 8, displayName: 'Dep', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-01' }, { userId: 9, displayName: 'Sup', avatarUrl: null, roleName: 'SUPPORTER', joinedAt: '2026-01-01' }, { userId: 10, displayName: 'Gst', avatarUrl: null, roleName: 'GUEST', joinedAt: '2026-01-01' }], meta: { page: 0, size: 20, total: 5, totalPages: 1 } }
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

  it('user_roles を持つ行（MEMBER / DEPUTY_ADMIN）にだけ出し、ADMIN・所属だけのサポーター・ゲストの行には出さない', async () => {
    const wrapper = await mountTable()
    expect(wrapper.find('[data-testid="member-role-select-7"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="member-role-select-8"]').exists()).toBe(true)
    for (const id of [1, 9, 10]) expect(wrapper.find(`[data-testid="member-role-select-${id}"]`).exists()).toBe(false)
  })

  it('権限なしには出ない', async () => {
    const wrapper = await mountTable({ canChangeRole: false })
    expect(wrapper.find('[data-testid="member-role-select-7"]').exists()).toBe(false)
  })

  it('候補は DEPUTY_ADMIN と MEMBER だけで、SUPPORTER・GUEST は公開側でもメンバー限定でも出さない', async () => {
    const wrapper = await mountTable()
    const labels = wrapper.find('[data-testid="member-role-select-7"]').findAll('option').map(o => o.text())
    expect(labels).toEqual([t('role.DEPUTY_ADMIN'), t('role.MEMBER')])
  })

  it('選ぶと既存の PATCH /members/{userId}/role を送る', async () => {
    const wrapper = await mountTable()
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('3')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/teams/team-a/members/7/role', { method: 'PATCH', body: { roleId: 3 } })
  })

  it('PATCH が失敗したら Select を確定済みのロールへ戻し、BE の文言（TEAM_073 等）をトーストに出す', async () => {
    const wrapper = await mountTable()
    mocks.api.mockRejectedValueOnce({ statusCode: 403, data: { error: { code: 'TEAM_073', message: 'メンバー限定のチームにはサポーターを追加できません' } } })
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('3')
    await flushPromises()
    expect(mocks.error).toHaveBeenCalledWith('メンバー限定のチームにはサポーターを追加できません')
    expect((wrapper.find('[data-testid="member-role-select-7"]').element as HTMLSelectElement).value).toBe('4')
  })

  it('PATCH から一覧の再同期が終わるまで、その行の Select は無効（他の行は有効）', async () => {
    const wrapper = await mountTable()
    let release: () => void = () => {}
    mocks.api.mockImplementationOnce(() => new Promise<void>((resolve) => { release = resolve }))
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('3')
    await flushPromises()
    expect(wrapper.find('[data-testid="member-role-select-7"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="member-role-select-8"]').attributes('disabled')).toBeUndefined()
    release()
    await flushPromises()
    expect(wrapper.find('[data-testid="member-role-select-7"]').attributes('disabled')).toBeUndefined()
  })
})
