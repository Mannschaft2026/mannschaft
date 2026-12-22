import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useExtendedScopeOpen, useRouteAvailability } from '~/composables/useRouteAvailability'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import type { ClosureState } from '~/constants/featureGates'

/**
 * 先行リリース A4-2 T1（CMP-261201-2347）: 範囲内画面から範囲外への導線を消す共通判定（試練・red 先行）。
 *
 * AC-2（単体部分） 閉鎖が開なら、範囲外へのリンクは従来どおり出る
 * AC-4 閉鎖状態が未取得（unknown）・取得失敗（unknown のまま）なら、閉鎖表に当たるリンクは隠す（fail-closed）
 * 機能別キー（GATE_ROUTE_MAP）の判定は従来の 5 出口と同じ（ON のときだけ出す。未取得は出さない）
 */

/** 閉鎖表に当たり、機能別キーには当たらないパス（/my/charts）。 */
const CLOSED_ONLY = '/my/charts'
/** 閉鎖表にも機能別キー（FEATURE_SHIFT_ENABLED）にも当たるパス。 */
const CLOSED_AND_GATED = '/teams/alpha/shifts'
/** 機能別キー（FEATURE_FAMILY_CARE_ENABLED）だけに当たるパス（閉鎖表には無い）。 */
const GATED_ONLY = '/me/care-links'
/** どちらにも当たらない範囲内パス。 */
const IN_SCOPE = '/todos'

function setClosure(state: ClosureState) {
  useFeatureFlagStore().closureState = state
}

describe('useRouteAvailability().isRouteAvailable', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    useFeatureFlagStore().flags = { FEATURE_SHIFT_ENABLED: true, FEATURE_FAMILY_CARE_ENABLED: true }
  })

  it.each<ClosureState>(['unknown', 'closed', 'open'])(
    '範囲内パスは閉鎖状態 %s によらず出る',
    (state) => {
      setClosure(state)
      expect(useRouteAvailability().isRouteAvailable(IN_SCOPE)).toBe(true)
    },
  )

  // 先行リリース A4-5 T9（AC-0d・AC-3k）: 印鑑の画面は範囲内。回覧板の「印鑑の設定へ」の誘導は閉鎖中も出る。隣の範囲外ルートは閉じたまま
  it.each<ClosureState>(['unknown', 'closed', 'open'])('/settings/seals は閉鎖状態 %s によらず出る（対照の閉鎖先は閉鎖中は出ない）', (state) => {
    setClosure(state)
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable('/settings/seals')).toBe(true)
    expect(isRouteAvailable(CLOSED_ONLY)).toBe(state === 'open')
  })

  it('(AC-4) 閉鎖状態が未取得（取得失敗で unknown のままを含む）なら閉鎖先を隠す', () => {
    setClosure('unknown')
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable(CLOSED_ONLY)).toBe(false)
    expect(isRouteAvailable(CLOSED_AND_GATED)).toBe(false)
  })

  it('閉鎖中は閉鎖先を隠す（機能別キーが ON でも）', () => {
    setClosure('closed')
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable(CLOSED_ONLY)).toBe(false)
    expect(isRouteAvailable(CLOSED_AND_GATED)).toBe(false)
  })

  it('(AC-2) 閉鎖が開なら閉鎖先も従来どおり出る', () => {
    setClosure('open')
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable(CLOSED_ONLY)).toBe(true)
    expect(isRouteAvailable(CLOSED_AND_GATED)).toBe(true)
  })

  it('閉鎖が開でも、機能別キーが OFF・未取得なら隠す（AND 評価）', () => {
    setClosure('open')
    useFeatureFlagStore().flags = {
      FEATURE_SHIFT_ENABLED: false,
      FEATURE_FAMILY_CARE_ENABLED: false,
    }
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable(CLOSED_AND_GATED)).toBe(false)
    expect(isRouteAvailable(GATED_ONLY)).toBe(false)
    useFeatureFlagStore().flags = {}
    expect(isRouteAvailable(GATED_ONLY)).toBe(false)
  })

  it('機能別キーだけに当たるパスは閉鎖状態に依存せずキーで決まる', () => {
    setClosure('unknown')
    expect(useRouteAvailability().isRouteAvailable(GATED_ONLY)).toBe(true)
  })

  it('クエリ・ハッシュ付きの文字列はパス部分で判定する', () => {
    setClosure('closed')
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable(`${CLOSED_ONLY}?tab=1#top`)).toBe(false)
    expect(isRouteAvailable(`${IN_SCOPE}?tab=1`)).toBe(true)
  })

  it('RouteLocationRaw のオブジェクト（path 指定）も判定できる', () => {
    setClosure('closed')
    const { isRouteAvailable } = useRouteAvailability()
    expect(isRouteAvailable({ path: CLOSED_ONLY, query: { a: '1' } })).toBe(false)
    expect(isRouteAvailable({ path: IN_SCOPE })).toBe(true)
  })

  it('外部 URL はアプリのルートではないので対象外（出す）', () => {
    setClosure('closed')
    expect(useRouteAvailability().isRouteAvailable('https://example.com/my/charts')).toBe(true)
  })

  it('閉鎖状態の変化に追従する（リアクティブ）', () => {
    const { isRouteAvailable } = useRouteAvailability()
    const visible = computed(() => isRouteAvailable(CLOSED_ONLY))
    setClosure('unknown')
    expect(visible.value).toBe(false)
    setClosure('open')
    expect(visible.value).toBe(true)
  })
})

describe('useRouteAvailability().filterAvailable', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('閉鎖中は閉鎖先の項目だけを落とし、順序を保つ', () => {
    setClosure('closed')
    const items = [{ to: IN_SCOPE }, { to: CLOSED_ONLY }, { to: '/dashboard' }]
    expect(useRouteAvailability().filterAvailable(items, (item) => item.to)).toEqual([
      { to: IN_SCOPE },
      { to: '/dashboard' },
    ])
  })

  it('(AC-2) 開放中は全件残す', () => {
    setClosure('open')
    const items = [{ to: IN_SCOPE }, { to: CLOSED_ONLY }]
    expect(useRouteAvailability().filterAvailable(items, (item) => item.to)).toEqual(items)
  })
})

describe('useExtendedScopeOpen', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it.each<[ClosureState, boolean]>([
    ['open', true],
    ['closed', false],
    ['unknown', false],
  ])('閉鎖状態 %s → %s（開のときだけ true）', (state, expected) => {
    setClosure(state)
    expect(useExtendedScopeOpen().value).toBe(expected)
  })
})
