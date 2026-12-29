// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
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
// 帰省は範囲外（A4-5 T5）。ロール変更の検証には関係しないので閉鎖側（列なし）で固定する。
// 操作者の判定（自分の行か）は認証ストアを読む。この検証には関係しないので未ログイン扱いで固定する（CMP-261225-1332）。
mockNuxtImport('useAuthStore', () => () => ({ user: null }))
mockNuxtImport('useExtendedScopeOpen', () => () => ({ value: false }))
// nuxt アプリの無い mount なので、共通の「見つかりません」状態は代役にする（このスペックの取得は失敗しない）。
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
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

  it('現ロールが MEMBER / DEPUTY_ADMIN / GUEST の行にだけ出し、ADMIN・所属だけのサポーターの行には出さない', async () => {
    const wrapper = await mountTable()
    expect(wrapper.find('[data-testid="member-role-select-7"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="member-role-select-8"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="member-role-select-10"]').exists()).toBe(true)
    for (const id of [1, 9]) expect(wrapper.find(`[data-testid="member-role-select-${id}"]`).exists()).toBe(false)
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

  it('GUEST は正式メンバーへ昇格できる（候補は降格先を含まない DEPUTY_ADMIN / MEMBER のまま）', async () => {
    const wrapper = await mountTable()
    const labels = wrapper.find('[data-testid="member-role-select-10"]').findAll('option').map(o => o.text())
    expect(labels).toEqual([t('role.DEPUTY_ADMIN'), t('role.MEMBER')])
    await wrapper.find('[data-testid="member-role-select-10"]').setValue('4')
    await flushPromises()
    expect(mocks.api).toHaveBeenCalledWith('/api/v1/teams/team-a/members/10/role', { method: 'PATCH', body: { roleId: 4 } })
  })

  it('失敗時の再描画は失敗した行だけで、他の行の Select は作り直さない', async () => {
    const wrapper = await mountTable()
    const other = wrapper.find('[data-testid="member-role-select-8"]').element
    const failed = wrapper.find('[data-testid="member-role-select-7"]').element
    mocks.api.mockRejectedValueOnce({ statusCode: 500, data: { error: { code: 'X' } } })
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('3')
    await flushPromises()
    expect(wrapper.find('[data-testid="member-role-select-8"]').element).toBe(other)
    expect(wrapper.find('[data-testid="member-role-select-7"]').element).not.toBe(failed)
  })

  it('別々の行の PATCH が続けて成功し、後の再取得が先の取得を中断しても、最後の再取得が終わるまで両方の行をロックする', async () => {
    const wrapper = await mountTable()
    const patches: Array<() => void> = []
    const gets: Array<() => void> = []
    const list = { data: [{ userId: 7, displayName: 'A', avatarUrl: null, roleName: 'DEPUTY_ADMIN', joinedAt: '2026-01-01' }, { userId: 8, displayName: 'Dep', avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01' }], meta: { page: 0, size: 20, total: 2, totalPages: 1 } }
    mocks.api.mockImplementation((url: string, opts?: { method?: string, signal?: AbortSignal }) => {
      if (opts?.method === 'PATCH') return new Promise<void>((resolve) => { patches.push(resolve) })
      if (url.includes('/members?')) {
        return new Promise((resolve, reject) => {
          opts?.signal?.addEventListener('abort', () => reject(new Error('aborted')))
          gets.push(() => resolve(list))
        })
      }
      return Promise.resolve({ data: [] })
    })
    await wrapper.find('[data-testid="member-role-select-7"]').setValue('3')
    await wrapper.find('[data-testid="member-role-select-8"]').setValue('4')
    await flushPromises()
    patches[0]!()
    await flushPromises()
    expect(gets).toHaveLength(1)
    patches[1]!()
    await flushPromises()
    expect(gets).toHaveLength(2)
    // 先の取得は中断された。最後の取得が終わるまで両方の行は無効のまま。
    expect(wrapper.find('[data-testid="member-role-select-7"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-testid="member-role-select-8"]').attributes('disabled')).toBeDefined()
    gets[1]!()
    await flushPromises()
    expect(wrapper.find('[data-testid="member-role-select-7"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-testid="member-role-select-8"]').attributes('disabled')).toBeUndefined()
  })
})
