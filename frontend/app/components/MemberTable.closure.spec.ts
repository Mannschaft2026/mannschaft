// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import { createI18n } from 'vue-i18n'
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import MemberTable from './MemberTable.vue'
import ja from '~/locales/ja/common.json'
import jaPrefecture from '~/locales/ja/prefecture.json'
import dePrefecture from '~/locales/de/prefecture.json'

// 先行リリース A4-5 T5（AC-1f・AC-1k・P2-11）: 帰省は範囲外。
// 閉鎖・未取得・取得失敗ではメンバー表の帰省の列を描かず、一括取得（GET .../members/return-stay-plans）を 0 件にする。
const h2 = vi.hoisted(() => ({ open: null as unknown as { value: boolean }, api: vi.fn(), memberCount: 1 }))
// 操作者の判定（自分の行か）は認証ストアを読む。この検証には関係しないので未ログイン扱いで固定する（CMP-261225-1332）。
mockNuxtImport('useAuthStore', () => () => ({ user: null }))
mockNuxtImport('useExtendedScopeOpen', () => () => h2.open)
// nuxt アプリの無い mount なので、共通の「見つかりません」状態は代役にする（このスペックの取得は失敗しない）。
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))
vi.mock('~/composables/useApi', () => ({ useApi: () => h2.api }))
vi.mock('~/composables/useNotification', () => ({ useNotification: () => ({ success: vi.fn(), error: vi.fn() }) }))
vi.mock('~/composables/useDatetime', () => ({ useDatetime: () => ({ formatDate: (v: string) => v }) }))
vi.mock('~/composables/useMemberProfileApi', () => ({ useMemberProfileApi: () => ({}) }))

h2.open = ref(false)
const STAY = 'return-stay-plans'
const stayCalls = () => h2.api.mock.calls.filter(([url]) => String(url).includes(STAY))

// 列ごとに見出しと本体を描く DataTable の代役（列が v-if で外れていれば見出しも出ない）
const Table = defineComponent({
  props: { value: { type: Array, default: () => [] } },
  setup(props, { slots }) {
    return () => h('div', slots.default?.().map((column) => {
      const p = column.props as { header?: string } | null
      return h('div', { 'data-col': p?.header }, props.value.map((data) => {
        const children = column.children as { body?: (scope: { data: unknown }) => ReturnType<typeof h>[] } | null
        return children?.body?.({ data })
      }))
    }))
  },
})

function members(count: number) {
  return Array.from({ length: count }, (_, i) => ({ userId: i + 1, displayName: `M${i + 1}`, avatarUrl: null, roleName: 'MEMBER', joinedAt: '2026-01-01' }))
}

let wrapper: VueWrapper | undefined
let stayItems: unknown[] = []
async function render(count: number, locale: 'ja' | 'de' = 'ja') {
  wrapper?.unmount()
  h2.api.mockReset().mockImplementation(async (url: string) => {
    if (String(url).includes(STAY)) return { data: { items: stayItems } }
    return { data: members(count), meta: { page: 0, size: 20, total: count, totalPages: 1 } }
  })
  wrapper = mount(MemberTable, {
    props: { scopeType: 'team', scopeId: 'team-a', canChangeRole: false, canRemove: false },
    global: {
      plugins: [createI18n({ legacy: false, locale, messages: { ja: { ...structuredClone(ja), ...jaPrefecture }, de: { ...dePrefecture } } as never })],
      stubs: { DataTable: Table, Column: true, RoleBadge: true, Button: true, Dialog: { template: '<div><slot /></div>' }, Tag: true, MemberProfileDetailDialog: true },
    },
  })
  await flushPromises()
  return wrapper
}
// 帰省の文言は common.json に無い（別の名前空間）ので、$t は鍵そのものを返す。その見出しで列の有無を見る
const stayHeader = () => 'returnStayPlan.memberPill.title'
const hasStayColumn = (w: VueWrapper) => w.findAll('[data-col]').some(el => el.attributes('data-col') === stayHeader())

beforeEach(() => { h2.open.value = false; stayItems = [] })

describe('メンバー表の帰省の閉鎖（AC-1f）', () => {
  it('閉鎖・未取得・取得失敗（open=false）で、メンバー 1 件以上でも列が無く一括取得が 0 件', async () => {
    const view = await render(3)
    expect(hasStayColumn(view)).toBe(false)
    expect(stayCalls()).toHaveLength(0)
    expect(h2.api.mock.calls.length).toBeGreaterThan(0) // メンバー一覧そのものは取る（範囲内）
  })

  it('開放中は列を描き、400 件で 1 回・401 件で 2 回取得する（対照）', async () => {
    h2.open.value = true
    const v400 = await render(400)
    expect(hasStayColumn(v400)).toBe(true)
    expect(stayCalls()).toHaveLength(1)
    const v401 = await render(401)
    expect(stayCalls()).toHaveLength(2)
    expect(hasStayColumn(v401)).toBe(true)
  })
})

describe('メンバー表の帰省の状態遷移（AC-1k・P2-11）', () => {
  it('メンバー 0 件なら開放中でも取得 0', async () => {
    h2.open.value = true
    await render(0)
    expect(stayCalls()).toHaveLength(0)
  })

  it('未取得→開放で 1 回だけ取り直して列を描き、開放→閉鎖で列を消し追加の取得をしない', async () => {
    const view = await render(3)
    expect(stayCalls()).toHaveLength(0)
    h2.open.value = true
    await flushPromises()
    expect(stayCalls()).toHaveLength(1)
    expect(hasStayColumn(view)).toBe(true)
    h2.open.value = false
    await flushPromises()
    expect(hasStayColumn(view)).toBe(false)
    expect(stayCalls()).toHaveLength(1)
  })

  it('未取得→閉鎖確定では 0 件のまま', async () => {
    await render(3)
    h2.open.value = false
    await flushPromises()
    expect(stayCalls()).toHaveLength(0)
  })
})

describe('帰省の詳細表示中の閉鎖（Codex P2）', () => {
  it('詳細を開いたまま 開放→閉鎖 になったら、ダイアログを閉じ選択済みの予定も捨てる', async () => {
    stayItems = [{ memberId: 1, plans: [{ id: 'p1', status: 'ACTIVE', planType: 'STAY', startDate: '2026-01-01', endDate: '2026-01-05', location: { countryCode: 'JP', prefectureCode: 'TKY', regionName: null } }] }]
    h2.open.value = true
    const view = await render(1)
    await view.get('button[aria-label="returnStayPlan.memberPill.title"]').trigger('click')
    const vm = view.vm as unknown as { returnStayDetailVisible: boolean, selectedReturnStayPlan: unknown }
    expect(vm.returnStayDetailVisible).toBe(true)
    h2.open.value = false
    await flushPromises()
    expect(vm.returnStayDetailVisible).toBe(false)
    expect(vm.selectedReturnStayPlan).toBeNull()
  })
})

describe('帰省先の表示', () => {
  const plan = (location: Record<string, string | null>) => [{ memberId: 1, plans: [{ id: 'p1', status: 'ACTIVE', planType: 'STAYING', startDate: '2026-01-01', endDate: '2026-01-05', location }] }]
  async function shown(location: Record<string, string | null>, locale: 'ja' | 'de') {
    stayItems = plan(location)
    h2.open.value = true
    const view = await render(1, locale)
    await view.get('[data-testid="return-stay-member-plan-p1"]').trigger('click')
    return view.findAll('dd')[1]!.text()
  }

  it.each([
    ['ja', { countryCode: 'JP', prefectureCode: '13', regionName: null }, '東京都'],
    ['de', { countryCode: 'JP', prefectureCode: '13', regionName: null }, 'Tokio'],
    ['ja', { countryCode: 'JP', prefectureCode: 'TKY', regionName: null }, 'TKY'],
    ['ja', { countryCode: 'US', prefectureCode: null, regionName: 'Texas' }, 'Texas'],
    ['ja', { countryCode: 'US', prefectureCode: null, regionName: null }, 'US'],
  ] as const)('%s: %o を %s と出す（県はコードでなく県名）', async (locale, location, expected) => {
    expect(await shown(location, locale)).toBe(expected)
  })
})
