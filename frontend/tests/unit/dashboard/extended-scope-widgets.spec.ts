// @vitest-environment happy-dom
/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 範囲外ウィジェットは BE のウィジェット一覧に従って描画し、
 * 閉鎖中（BE が一覧に載せない）は描画も部品の読み込みも範囲外 API の呼び出しもしない。
 */
import { readdirSync, readFileSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { flushPromises, mount } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref, type Ref } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useDashboardWidgets, WidgetKeyMap } from '~/composables/useDashboardWidgets'
import {
  EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS,
  EXTENDED_SCOPE_PROFILE_COMPONENTS,
  EXTENDED_SCOPE_WIDGET_COMPONENTS,
  isExtendedScopeWidget,
} from '~/utils/extendedScopeWidgets'
import DashboardExtendedScopeWidget from '~/components/dashboard/DashboardExtendedScopeWidget.vue'

const external = vi.hoisted(() => ({
  api: vi.fn(),
  settings: vi.fn(),
  auth: vi.fn(),
  recruitmentApi: vi.fn(),
  recruitmentLoaded: vi.fn(),
}))

vi.mock('~/composables/useApi', () => ({ useApi: () => external.api }))
vi.mock('~/stores/useAuthStore', () => ({ useAuthStore: () => external.auth() }))
vi.mock('#app/composables/asyncData', () => ({
  useAsyncData: (...args: unknown[]) => external.settings(...args),
}))
vi.mock('#app/nuxt', () => ({ useNuxtApp: () => ({ $i18n: { t: (key: string) => key } }) }))
// 範囲外ウィジェットの部品（遅延読み込み）。読み込まれたこと・範囲外 API を叩いたことを数える。
vi.mock('~/components/widgets/WidgetRecruitmentFeed.vue', () => {
  external.recruitmentLoaded()
  return {
    __esModule: true,
    default: defineComponent({
      props: { note: { type: String, default: '' } },
      setup(props) {
        external.recruitmentApi('/api/v1/me/recruitment-feed')
        return () => h('div', { 'data-testid': 'recruitment-feed' }, props.note)
      },
    }),
  }
})

/** BE が閉鎖中に返す個人ウィジェット一覧（範囲外キーを含まない）。 */
const CLOSED_PERSONAL_KEYS = ['NOTICES', 'PERSONAL_CALENDAR', 'PERSONAL_WEATHER', 'TIMETABLE_NOTES', 'PERSONAL_BLOG']
/** BE が開いているときに足す範囲外キー（個人）。 */
const EXTENDED_PERSONAL_KEYS = [
  'TIMETABLE_TODAY', 'PERSONAL_EVENT_DISMISSAL_REMINDER', 'PERSONAL_DINOSAUR_RANCH', 'RETURN_STAY_PLAN',
  'PERSONAL_REFLECTION_TODAY', 'PERSONAL_FAVORITES', 'RECRUITMENT_FEED', 'MY_RECRUITMENTS', 'MY_CORKBOARD',
  'VILLAGE_LOBBY_DIGEST',
]
/** BE の範囲外キー（チーム・組織。BE の WidgetKey#isExtendedScope と同じ）。 */
const EXTENDED_SCOPE_KEYS = {
  team: ['TEAM_TOURNAMENT_RECORD', 'TEAM_DIVISION_STANDINGS', 'TEAM_MATCH_SUMMARY'],
  organization: ['ORG_TOURNAMENT_SUMMARY'],
}

let owner: Ref<string>

function settings(keys: string[], status: 'success' | 'error' | 'pending' = 'success') {
  external.settings.mockImplementation(() => ({
    data: ref(status === 'success' ? keys.map((widgetKey, i) => ({ widgetKey, visible: true, sortOrder: i })) : []),
    status: ref(status),
    execute: vi.fn().mockResolvedValue(undefined),
  }))
}

function render(scope: 'personal' | 'team' | 'organization') {
  let widgets!: ReturnType<typeof useDashboardWidgets>
  const wrapper = mount(defineComponent({
    setup() {
      widgets = scope === 'personal' ? useDashboardWidgets('personal') : useDashboardWidgets(scope, 'scope-a', 'ADMIN')
      return () => null
    },
  }))
  return { widgets, wrapper }
}

const keysOf = (list: { key: string }[]) => list.map(w => w.key)

beforeEach(() => {
  vi.clearAllMocks()
  owner = ref('viewer-a')
  external.auth.mockImplementation(() => ({ get user() { return { id: owner.value } } }))
  external.api.mockResolvedValue({})
})

describe('部品表と BE キーの対応', () => {
  it('部品表のウィジェットはすべて BE キーを持ち、BE の範囲外キーに対応する', () => {
    const extendedBeKeys = new Set([...EXTENDED_PERSONAL_KEYS, ...EXTENDED_SCOPE_KEYS.team, ...EXTENDED_SCOPE_KEYS.organization])
    for (const feKey of Object.keys(EXTENDED_SCOPE_WIDGET_COMPONENTS)) {
      const be = Object.values(WidgetKeyMap[feKey] ?? {})
      expect(be.length, feKey).toBeGreaterThan(0)
      for (const k of be) expect(extendedBeKeys.has(k), `${feKey} → ${k}`).toBe(true)
    }
  })

  it('クイックメモ（BE TIMETABLE_NOTES・範囲内の quickmemo）は範囲外にしない', () => {
    expect(isExtendedScopeWidget('quick-memo')).toBe(false)
  })
})

describe('useDashboardWidgets: BE のウィジェット一覧に従う', () => {
  it('閉鎖中（BE が範囲外キーを返さない）: 個人の表示・設定候補に範囲外ウィジェットが無い', () => {
    settings(CLOSED_PERSONAL_KEYS)
    const { widgets, wrapper } = render('personal')
    for (const list of [widgets.visibleWidgets.value, widgets.sortedWidgets.value, widgets.availableWidgets.value]) {
      expect(keysOf(list).filter(isExtendedScopeWidget)).toEqual([])
    }
    // 範囲内（クイックメモ等）は残る
    expect(keysOf(widgets.visibleWidgets.value)).toEqual(expect.arrayContaining(['quick-memo', 'weather']))
    wrapper.unmount()
  })

  it('開（BE が範囲外キーを返す）: 範囲外ウィジェットが復活する', () => {
    settings([...CLOSED_PERSONAL_KEYS, ...EXTENDED_PERSONAL_KEYS])
    const { widgets, wrapper } = render('personal')
    expect(keysOf(widgets.visibleWidgets.value)).toEqual(expect.arrayContaining(
      ['recruitment-feed', 'my-corkboard', 'dinosaur-ranch', 'favorites', 'village-lobby-digest']))
    wrapper.unmount()
  })

  it.each(['error', 'pending'] as const)('一覧が %s（未確定）のときは範囲外ウィジェットを出さない', (status) => {
    settings([], status)
    const { widgets, wrapper } = render('personal')
    expect(keysOf(widgets.sortedWidgets.value).filter(isExtendedScopeWidget)).toEqual([])
    wrapper.unmount()
  })

  it.each(['team', 'organization'] as const)('%s: 閉鎖中は大会・試合ウィジェットが無く、開けば出る', (scope) => {
    const inScope = scope === 'team' ? ['TEAM_NOTICES', 'TEAM_LATEST_POSTS'] : ['ORG_NOTICES', 'ORG_LATEST_POSTS']
    settings(inScope)
    const closed = render(scope)
    expect(keysOf(closed.widgets.sortedWidgets.value).filter(isExtendedScopeWidget)).toEqual([])
    expect(keysOf(closed.widgets.sortedWidgets.value)).toContain('timeline')
    closed.wrapper.unmount()

    settings([...inScope, ...EXTENDED_SCOPE_KEYS[scope]])
    const open = render(scope)
    const expected = scope === 'team'
      ? ['team-standings-record', 'team-division-standings', 'team-match-summary']
      : ['org-tournament-summary']
    expect(keysOf(open.widgets.sortedWidgets.value)).toEqual(expect.arrayContaining(expected))
    open.wrapper.unmount()
  })

  it('閉鎖中の保存（PUT）に範囲外キーを含めない（BE の保存値に触れない）', async () => {
    settings(CLOSED_PERSONAL_KEYS)
    const { widgets, wrapper } = render('personal')
    widgets.toggleWidget('weather')
    await flushPromises()
    const put = external.api.mock.calls.find(call => (call[1] as { method?: string } | undefined)?.method === 'PUT')
    expect(put).toBeDefined()
    const sent = (put![1] as { body: { widgets: { widgetKey: string }[] } }).body.widgets.map(w => w.widgetKey)
    expect(sent).not.toEqual(expect.arrayContaining(['RECRUITMENT_FEED']))
    expect(sent.filter(k => EXTENDED_PERSONAL_KEYS.includes(k))).toEqual([])
    wrapper.unmount()
  })
})

describe('DashboardExtendedScopeWidget: 描画されたときだけ部品を読み込み、範囲外 API を叩く', () => {
  it('描画しなければ（閉鎖中は親が渡さない）部品を読み込まず API も呼ばない。描画すれば読み込んで props を渡す', async () => {
    const show = ref(false)
    const wrapper = mount(defineComponent({
      setup() {
        return () => show.value ? h(DashboardExtendedScopeWidget, { widgetKey: 'recruitment-feed', note: 'n1' }) : null
      },
    }))
    await flushPromises()
    expect(external.recruitmentLoaded).not.toHaveBeenCalled()
    expect(external.recruitmentApi).not.toHaveBeenCalled()

    show.value = true
    await nextTick()
    await flushPromises()
    await vi.dynamicImportSettled()
    await flushPromises()
    expect(external.recruitmentApi).toHaveBeenCalledWith('/api/v1/me/recruitment-feed')
    expect(wrapper.get('[data-testid="recruitment-feed"]').text()).toBe('n1')
    wrapper.unmount()
  })

  it('範囲内のキーには何も描画しない', () => {
    const wrapper = mount(DashboardExtendedScopeWidget, { props: { widgetKey: 'weather' } })
    expect(wrapper.html()).toBe('<!--v-if-->')
  })
})

describe('番人: ダッシュボードは範囲外ウィジェットの部品を直接参照しない', () => {
  const APP = join(__dirname, '../../../app')
  const registrySource = readFileSync(join(APP, 'utils/extendedScopeWidgets.ts'), 'utf8')
  const registered = [...registrySource.matchAll(/import\('~\/(components\/[^']+\.vue)'\)/g)].map(m => m[1]!)
  /** 範囲外の画面（範囲外ページの部品）での直接参照は対象外（例: 牧場ページ自体が牧場ウィジェットを使う）。 */
  const ALLOWED: Record<string, string[]> = {
    'components/widgets/WidgetRanch.vue': ['components/ranch/RanchPageContent.vue'],
  }

  function vueFiles(dir: string): string[] {
    return readdirSync(dir).flatMap((name) => {
      const p = join(dir, name)
      return statSync(p).isDirectory() ? vueFiles(p) : (p.endsWith('.vue') ? [p] : [])
    })
  }

  it('部品表にはウィジェット 14 キー、管理者レンズ 6 キー、プロフィールの通報部品がある', () => {
    expect(registered).toHaveLength(21)
    expect(registered.length).toBe(
      Object.keys(EXTENDED_SCOPE_WIDGET_COMPONENTS).length + Object.keys(EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS).length
        + Object.keys(EXTENDED_SCOPE_PROFILE_COMPONENTS).length,
    )
    expect(Object.keys(EXTENDED_SCOPE_PROFILE_COMPONENTS)).toEqual(['person-report-dialog'])
    expect(Object.keys(EXTENDED_SCOPE_ADMIN_WIDGET_COMPONENTS).sort()).toEqual([
      'ADMIN_ORG_BUDGET', 'ADMIN_ORG_PAYMENTS', 'ADMIN_ORG_REPORTS',
      'ADMIN_TEAM_BUDGET', 'ADMIN_TEAM_REPORTS', 'ADMIN_TEAM_RESERVATIONS',
    ])
  })

  it('部品表の部品をタグ（Lazy 付き・ケバブ含む）や静的 import で参照する .vue は無い', () => {
    const files = [...vueFiles(join(APP, 'components')), ...vueFiles(join(APP, 'pages')), ...vueFiles(join(APP, 'layouts'))]
    const offenders: string[] = []
    for (const comp of new Set(registered)) {
      const name = comp.split('/').pop()!.replace(/\.vue$/, '')
      const kebab = name.replace(/([a-z0-9])([A-Z])/g, '$1-$2').toLowerCase()
      const tag = new RegExp(`<(?:Lazy)?${name}\\b|<(?:lazy-)?${kebab}\\b`)
      const staticImport = new RegExp(`from\\s+['"][^'"]*/${name}\\.vue['"]`)
      for (const file of files) {
        const rel = relative(APP, file).replace(/\\/g, '/')
        if (rel === comp || (ALLOWED[comp] ?? []).includes(rel)) continue
        const src = readFileSync(file, 'utf8')
        if (tag.test(src) || staticImport.test(src)) offenders.push(`${rel} → ${name}`)
      }
    }
    expect(offenders).toEqual([])
  })
})
