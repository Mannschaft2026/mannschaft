// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { computed, defineComponent, h, ref } from 'vue'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import SkillsPage from './skills.vue'
import { useScopeNotFound } from '~/composables/useScopeNotFound'

/**
 * CMP-261012-0313 F-AC3 / F-AC4 / F-AC6: 資格画面の閲覧範囲・非メンバー案内・カテゴリ反映。
 *
 * 子コンポーネントはスタブにし、「何を描画するか（= どの API を呼ぶ子を出すか）」を検証する。
 * スタブの子は API を呼ばないので、search / matrix を呼ぶ子（SkillList scope=all / SkillMatrix）が
 * 描画されないことをもって「API を呼ばない」ことを担保する。
 */

const api = vi.hoisted(() => ({ getSkillCategories: vi.fn() }))
const notify = vi.hoisted(() => ({ success: vi.fn(), error: vi.fn() }))
const perm = vi.hoisted(() => ({
  roleName: null as { value: string | null } | null,
  permissions: null as { value: string[] } | null,
  loadPermissions: vi.fn(),
}))
const spies = vi.hoisted(() => ({
  listRefresh: vi.fn(),
  listRefreshCategories: vi.fn(),
  matrixRefresh: vi.fn(),
}))

vi.mock('vue-i18n', () => ({ useI18n: () => ({ t: (key: string) => key }) }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'e2e' } }))
// useTeamAccessGate が先にチーム詳細を引くため、200 を返して本文の処理へ進ませる（CMP-261124-0159 PR-F2d）。
mockNuxtImport('useTeamApi', () => () => ({ getTeam: vi.fn().mockResolvedValue({ data: { id: 'team-one', numericId: 1 } }) }))
// happy-dom 環境は Nuxt アプリが無いので、useScopeNotFound が使う useState をキー単位の ref で代替する
const nuxtStates = vi.hoisted(() => new Map<string, unknown>())
mockNuxtImport('useErrorHandler', () => () => ({ handleApiError: vi.fn() }))
mockNuxtImport('useState', () => <T>(key: string, init?: () => T) => {
  if (!nuxtStates.has(key)) nuxtStates.set(key, ref(init?.()))
  return nuxtStates.get(key)
})
mockNuxtImport('useSkillApi', () => () => api)
mockNuxtImport('useNotification', () => () => notify)
mockNuxtImport('useRoleAccess', () => () => {
  const roleName = perm.roleName!
  const permissions = perm.permissions!
  return {
    roleName,
    permissions,
    loadPermissions: perm.loadPermissions,
    can: (p: string) => permissions.value.includes(p),
    isAdmin: computed(() => roleName.value === 'ADMIN' || roleName.value === 'SYSTEM_ADMIN'),
    isAdminOrDeputy: computed(() => ['ADMIN', 'SYSTEM_ADMIN', 'DEPUTY_ADMIN'].includes(roleName.value ?? '')),
    isMember: computed(() => ['ADMIN', 'SYSTEM_ADMIN', 'DEPUTY_ADMIN', 'MEMBER'].includes(roleName.value ?? '')),
  }
})

const passthrough = (name: string) =>
  defineComponent({ name, setup: (_, { slots }) => () => h('div', { 'data-stub': name }, slots.default?.()) })

const SkillList = defineComponent({
  name: 'SkillList',
  props: { teamId: String, canManage: Boolean, scope: { type: String, default: 'all' } },
  emits: ['create', 'edit', 'verify', 'changed'],
  setup(p, { expose, emit }) {
    expose({ refresh: spies.listRefresh, refreshCategories: spies.listRefreshCategories })
    return () => h('div', { 'data-test': 'skill-list', 'data-scope': p.scope, onClick: () => emit('changed') })
  },
})
const SkillForm = defineComponent({
  name: 'SkillForm',
  props: { teamId: String, skill: null, categories: { type: Array, default: () => [] }, visible: Boolean, canManageCategories: Boolean },
  emits: ['saved', 'update:visible'],
  setup(p, { emit }) {
    return () =>
      h('button', { 'data-test': 'skill-form', 'data-can-manage': String(p.canManageCategories), onClick: () => emit('saved') })
  },
})
const SkillMatrix = defineComponent({
  name: 'SkillMatrix',
  props: { teamId: String },
  setup(_, { expose }) {
    expose({ refresh: spies.matrixRefresh })
    return () => h('div', { 'data-test': 'skill-matrix' })
  },
})
const SkillCategoryManager = defineComponent({
  name: 'SkillCategoryManager',
  props: { teamId: String },
  emits: ['changed'],
  setup(_, { emit }) {
    return () => h('button', { 'data-test': 'category-manager', onClick: () => emit('changed') })
  },
})
const DashboardEmptyState = defineComponent({
  name: 'DashboardEmptyState',
  props: { icon: String, message: String },
  setup: (p) => () => h('div', { 'data-test': 'empty', 'data-icon': p.icon }, p.message),
})
const DashboardErrorState = defineComponent({
  name: 'DashboardErrorState',
  props: { error: null, message: String },
  emits: ['retry'],
  setup: (p, { emit }) => () =>
    h('button', { 'data-test': 'error-state', onClick: () => emit('retry') }, p.message),
})
const stubs = {
  DashboardErrorState,
  SkillList,
  SkillMatrix,
  SkillCategoryManager,
  DashboardEmptyState,
  SkillForm,
  PageHeader: true,
  PageLoading: true,
  Tabs: passthrough('Tabs'),
  TabList: passthrough('TabList'),
  Tab: passthrough('Tab'),
  TabPanels: passthrough('TabPanels'),
  TabPanel: passthrough('TabPanel'),
}

function setRole(roleName: string | null, permissions: string[] = []) {
  perm.roleName = ref(roleName)
  perm.permissions = ref(permissions)
  perm.loadPermissions.mockResolvedValue({ ok: true })
}

let wrapper: VueWrapper | undefined
async function render() {
  wrapper = mount(SkillsPage, { global: { stubs } })
  await flushPromises()
  return wrapper
}
const has = (w: VueWrapper, test: string) => w.find(`[data-test="${test}"]`).exists()

beforeEach(() => {
  vi.clearAllMocks()
  api.getSkillCategories.mockResolvedValue({ data: [] })
  setRole('MEMBER')
})
afterEach(() => {
  useScopeNotFound().reset()
  wrapper?.unmount()
  wrapper = undefined
})

describe('skills.vue: F-AC3 閲覧範囲', () => {
  it('ADMIN は全員一覧・マトリクス・カテゴリ管理が出る', async () => {
    setRole('ADMIN', ['MANAGE_MEMBER'])
    const w = await render()
    expect(w.find('[data-test="skill-list"]').attributes('data-scope')).toBe('all')
    expect(has(w, 'skill-matrix')).toBe(true)
    expect(has(w, 'category-manager')).toBe(true)
  })

  it('SYSTEM_ADMIN も全員一覧・マトリクスが出る', async () => {
    setRole('SYSTEM_ADMIN', [])
    const w = await render()
    expect(w.find('[data-test="skill-list"]').attributes('data-scope')).toBe('all')
    expect(has(w, 'skill-matrix')).toBe(true)
  })

  it('MANAGE_MEMBER を持つ DEPUTY_ADMIN は全員一覧・マトリクス・カテゴリ管理が出る', async () => {
    setRole('DEPUTY_ADMIN', ['MANAGE_MEMBER'])
    const w = await render()
    expect(w.find('[data-test="skill-list"]').attributes('data-scope')).toBe('all')
    expect(has(w, 'skill-matrix')).toBe(true)
    expect(has(w, 'category-manager')).toBe(true)
  })

  it('MANAGE_MEMBER を持たない DEPUTY_ADMIN は自分の資格だけ（マトリクス・カテゴリ管理なし）', async () => {
    setRole('DEPUTY_ADMIN', ['MANAGE_CONTENT'])
    const w = await render()
    expect(w.find('[data-test="skill-list"]').attributes('data-scope')).toBe('mine')
    expect(has(w, 'skill-matrix')).toBe(false)
    expect(has(w, 'category-manager')).toBe(false)
  })

  it('一般 MEMBER は自分の資格だけ（マトリクス・カテゴリ管理なし）', async () => {
    setRole('MEMBER', ['MANAGE_MEMBER'])
    const w = await render()
    expect(w.find('[data-test="skill-list"]').attributes('data-scope')).toBe('mine')
    expect(has(w, 'skill-matrix')).toBe(false)
    expect(has(w, 'category-manager')).toBe(false)
  })
})

describe('skills.vue: F-AC4 非メンバー', () => {
  it.each(['SUPPORTER', 'GUEST', null])('%s には独自の権限なし案内を出さず共通の見つかりません表示（notFound）へ寄せ、資格系 API を呼ばない', async (role) => {
    setRole(role)
    const w = await render()
    // CMP-261125-1108: 権限や所属を示唆する案内は出さず、シェルが本文を ScopeNotFound に置換する
    expect(w.find('[data-test="empty"]').exists()).toBe(false)
    expect(useScopeNotFound().notFound.value).toBe(true)
    expect(has(w, 'skill-list')).toBe(false)
    expect(has(w, 'skill-matrix')).toBe(false)
    expect(has(w, 'category-manager')).toBe(false)
    expect(api.getSkillCategories).not.toHaveBeenCalled()
    expect(notify.error).not.toHaveBeenCalled()
  })

  it('権限情報の取得に失敗したら失敗通知し、「権限なし」ではなく再試行付きエラー表示にする', async () => {
    setRole(null)
    perm.loadPermissions.mockResolvedValue({ ok: false, error: new Error('500') })
    const w = await render()
    expect(notify.error).toHaveBeenCalled()
    expect(has(w, 'error-state')).toBe(true)
    expect(has(w, 'empty')).toBe(false)
    expect(has(w, 'skill-list')).toBe(false)
    expect(api.getSkillCategories).not.toHaveBeenCalled()
  })

  it('再試行で権限・カテゴリを再取得し、成功すれば通常表示へ戻る', async () => {
    setRole(null)
    perm.loadPermissions.mockResolvedValueOnce({ ok: false, error: new Error('503') })
    const w = await render()
    expect(has(w, 'error-state')).toBe(true)
    // 再試行時は権限取得が成功し、ロールが解決される
    perm.loadPermissions.mockImplementationOnce(async () => {
      perm.roleName!.value = 'ADMIN'
      perm.permissions!.value = ['MANAGE_MEMBER']
      return { ok: true }
    })
    await w.find('[data-test="error-state"]').trigger('click')
    await flushPromises()
    expect(perm.loadPermissions).toHaveBeenCalledTimes(2)
    expect(api.getSkillCategories).toHaveBeenCalledTimes(1)
    expect(has(w, 'error-state')).toBe(false)
    expect(w.find('[data-test="skill-list"]').attributes('data-scope')).toBe('all')
  })

  it('再試行も失敗したらエラー表示のまま', async () => {
    setRole(null)
    perm.loadPermissions.mockResolvedValue({ ok: false, error: new Error('503') })
    const w = await render()
    await w.find('[data-test="error-state"]').trigger('click')
    await flushPromises()
    expect(perm.loadPermissions).toHaveBeenCalledTimes(2)
    expect(has(w, 'error-state')).toBe(true)
    expect(has(w, 'skill-list')).toBe(false)
    expect(api.getSkillCategories).not.toHaveBeenCalled()
  })
})

describe('skills.vue: F-AC6 カテゴリ変更の反映', () => {
  it('changed を受けたら登録フォーム用カテゴリ・一覧のカテゴリ・マトリクスを再取得する', async () => {
    setRole('ADMIN', ['MANAGE_MEMBER'])
    const w = await render()
    expect(api.getSkillCategories).toHaveBeenCalledTimes(1)
    await w.find('[data-test="category-manager"]').trigger('click')
    await flushPromises()
    expect(api.getSkillCategories).toHaveBeenCalledTimes(2)
    expect(spies.listRefreshCategories).toHaveBeenCalledTimes(1)
    expect(spies.matrixRefresh).toHaveBeenCalledTimes(1)
  })

  it('登録フォーム用カテゴリの再取得に失敗したら握りつぶさずエラー通知する', async () => {
    setRole('ADMIN', ['MANAGE_MEMBER'])
    const w = await render()
    api.getSkillCategories.mockRejectedValue(new Error('500'))
    await w.find('[data-test="category-manager"]').trigger('click')
    await flushPromises()
    expect(notify.error).toHaveBeenCalled()
  })
})

describe('skills.vue: ALIC-2 資格の登録・承認・削除の後にマトリクスも最新にする', () => {
  it('一覧から changed（承認・削除の成功）を受けたらマトリクスを再取得する', async () => {
    setRole('ADMIN', ['MANAGE_MEMBER'])
    const w = await render()
    await w.find('[data-test="skill-list"]').trigger('click')
    await flushPromises()
    expect(spies.matrixRefresh).toHaveBeenCalledTimes(1)
  })

  it('登録・編集フォームの saved を受けたら一覧とマトリクスを再取得する', async () => {
    setRole('ADMIN', ['MANAGE_MEMBER'])
    const w = await render()
    await w.find('[data-test="skill-form"]').trigger('click')
    await flushPromises()
    expect(spies.listRefresh).toHaveBeenCalledTimes(1)
    expect(spies.matrixRefresh).toHaveBeenCalledTimes(1)
  })

  it('マトリクスを持たない一般メンバーが changed / saved を発火しても落ちない', async () => {
    setRole('MEMBER')
    const w = await render()
    await w.find('[data-test="skill-list"]').trigger('click')
    await w.find('[data-test="skill-form"]').trigger('click')
    await flushPromises()
    expect(spies.listRefresh).toHaveBeenCalledTimes(1)
    expect(notify.error).not.toHaveBeenCalled()
  })
})

describe('skills.vue: ALIC-1 フォームへカテゴリ管理の可否を渡す', () => {
  it.each([
    ['ADMIN', ['MANAGE_MEMBER'], 'true'],
    ['MEMBER', [], 'false'],
  ])('ロール %s のとき canManageCategories は（期待値 %#）', async (role, perms, expected) => {
    setRole(role, perms)
    const w = await render()
    expect(w.find('[data-test="skill-form"]').attributes('data-can-manage')).toBe(expected)
  })
})
