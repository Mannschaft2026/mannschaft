import { describe, it, expect, beforeAll, beforeEach, vi } from 'vitest'
import { mountSuspended, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import MyPageHub from '~/pages/my/index.vue'
import { matchGateKey } from '~/constants/featureGates'
import type { CareLinkResponse } from '~/types/careLink'

/**
 * マイページハブ `pages/my/index.vue` の機能フラグ連動のユニットテスト。
 *
 * 背景（CMP-260909-1141 Phase 1）: 実装済みなのに導線が1本も無かった金銭3画面
 * （領収書一覧・後見まとめ払い・大会参加費）へのカードをここに追加した。
 * 同時に、従来カードを無条件描画していた既存の穴（フラグを閉じると
 * 「カードは見えるのにクリックすると feature-gate middleware に弾かれる」）を塞いだ。
 *
 * 検証観点:
 *   MY-001 全フラグ有効 → 追加した金銭3画面のカードがすべて描画される
 *   MY-002 FEATURE_BILLING_PAYMENT_ENABLED を落とす → 領収書カードだけが消える
 *   MY-003 FEATURE_FAMILY_CARE_ENABLED を落とす → 後見まとめ払いカードだけが消える
 *   MY-004 全フラグ無効 → ガード対象カードは全消滅、ガード対象外カードは残る
 *   MY-005 ゲート対応表の前提固定（`/me/tournament-fees` はガード対象外であること等）
 *
 * Phase 2（シフト2画面）で追加した観点:
 *   MY-006 ゲート対応表の前提固定（シフト3画面はいずれも `FEATURE_SHIFT_ENABLED` 配下）
 *   MY-007 全フラグ有効 → `/my/shifts` と `/my/shift-availability` のカードが描画される
 *   MY-008 FEATURE_SHIFT_ENABLED を落とす → シフト3画面のカードが消え、他のカードは残る
 *
 * ## 偽陽性（常に緑）にしないための作り
 * 「描画される」だけを見るテストはフラグ判定を外しても緑のままになる。よって
 *   ① 同一の DOM に対して「フラグを落とすと**消える**」ことを対で確認し、
 *   ② 消える対象と消えない対象を**同じアサーション内で並べて**比較する
 *      （フィルタが全消し・全残しに退化したらどちらかが必ず落ちる）。
 * さらに MY-004 は「全部消える」誤実装を、MY-002/003 は「1つも消えない」誤実装を殺す。
 */

// ── ページが依存する副作用（オンボーディング件数取得）の遮断 ──
const mockListMyProgresses = vi.fn(async () => [] as { status: string }[])
mockNuxtImport('useOnboardingApi', () => () => ({
  listMyProgresses: mockListMyProgresses,
}))

type CareRecipient = Pick<CareLinkResponse, 'careRecipientUserId' | 'careRecipientDisplayName' | 'careCategory' | 'status'>
const mockGetMyRecipients = vi.fn<() => Promise<{ data: CareRecipient[] }>>()
mockNuxtImport('useCareLinkApi', () => () => ({ getMyRecipients: mockGetMyRecipients }))

const mockCaptureQuiet = vi.fn()
mockNuxtImport('useErrorReport', () => () => ({
  captureQuiet: mockCaptureQuiet,
  captureError: vi.fn(),
}))

// ── 機能フラグストアのスタブ（middleware 側のテストと同じ差し替え方） ──
let disabledKeys: Set<string>
// 先行リリースの閉鎖状態（A4-2）。既存の各ケースは開で検証し、閉鎖中・未取得は専用ケースで切り替える。
let closureState: 'open' | 'closed' | 'unknown' = 'open'
mockNuxtImport('useFeatureFlagStore', () => () => ({
  get closureState() {
    return closureState
  },
  publicLoaded: true,
  isEnabled: (key: string) => !disabledKeys.has(key),
  loadPublicFlags: vi.fn(async () => {}),
}))

/** 追加した金銭3画面のパス。 */
const RECEIPTS = '/me/payments/receipts'
const BULK_PAYMENT = '/me/guardianship/bulk-payment'
const TOURNAMENT_FEES = '/me/tournament-fees'

/**
 * Phase 2 で導線を追加したシフト2画面と、既にカードがあった `/my/shift`。
 * 3枚はいずれも `FEATURE_SHIFT_ENABLED` 配下なので、フラグを落とすと同時に消える。
 */
const MY_SHIFT = '/my/shift'
const MY_SHIFTS = '/my/shifts'
const SHIFT_AVAILABILITY = '/my/shift-availability'

/** 描画されたカードの遷移先パス一覧を取る（文言に依存しないのでロケール非依存）。 */
async function renderedLinks(): Promise<string[]> {
  const wrapper = await mountSuspended(MyPageHub)
  await flushPromises()
  const links = wrapper.findAll('a[href]').map((a) => a.attributes('href') ?? '')
  wrapper.unmount()
  return links
}

/**
 * ウォームアップマウント（既存の `ReservationMyWaitlistList.spec.ts` 等と同じ対処）。
 *
 * `mountSuspended` の初回呼び出しは、ページと依存ツリーの transform コストを
 * そのテストの `testTimeout`（既定5秒）内で負担する。環境が重いとこの初回コストだけで
 * 1件目が確定的に timeout する（実測: 本ファイルで 4 件すべて 5s 超過）。
 * 大きい `hookTimeout` を持つ `beforeAll` で使い捨てマウントして前払いし、各 it は
 * 既定の testTimeout のまま安定させる。`testTimeout` を全体で引き上げると他テストの
 * 本物の hang を隠すため行わない。
 */
beforeAll(async () => {
  disabledKeys = new Set()
  mockGetMyRecipients.mockResolvedValue({ data: [] })
  const warmup = await mountSuspended(MyPageHub)
  warmup.unmount()
})

describe('pages/my/index.vue — カードの機能フラグ連動', () => {
  beforeEach(() => {
    disabledKeys = new Set()
    closureState = 'open'
    mockListMyProgresses.mockClear()
    mockGetMyRecipients.mockReset().mockResolvedValue({ data: [] })
  })

  it('MY-005: ゲート対応表の前提（金銭3画面の gate_key）', () => {
    expect(matchGateKey(RECEIPTS)).toBe('FEATURE_BILLING_PAYMENT_ENABLED')
    expect(matchGateKey(BULK_PAYMENT)).toBe('FEATURE_FAMILY_CARE_ENABLED')
    // 大会参加費は棚卸し台帳に gate_key が無く、ガード対象外である。
    expect(matchGateKey(TOURNAMENT_FEES)).toBeNull()
  })

  it('MY-001: 全フラグ有効なら金銭3画面のカードがすべて出る', async () => {
    const links = await renderedLinks()
    expect(links).toContain(RECEIPTS)
    expect(links).toContain(BULK_PAYMENT)
    expect(links).toContain(TOURNAMENT_FEES)
  })

  it('MY-002: 決済フラグを落とすと領収書カードだけが消える', async () => {
    disabledKeys = new Set(['FEATURE_BILLING_PAYMENT_ENABLED'])
    const links = await renderedLinks()
    expect(links).not.toContain(RECEIPTS)
    // 巻き添えで全部消える実装（フィルタの退化）を殺すための対のアサーション。
    expect(links).toContain(BULK_PAYMENT)
    expect(links).toContain(TOURNAMENT_FEES)
  })

  it('MY-003: 家族ケアフラグを落とすと後見まとめ払いカードだけが消える', async () => {
    disabledKeys = new Set(['FEATURE_FAMILY_CARE_ENABLED'])
    const links = await renderedLinks()
    expect(links).not.toContain(BULK_PAYMENT)
    expect(links).toContain(RECEIPTS)
    expect(links).toContain(TOURNAMENT_FEES)
  })

  it('MY-004: 全フラグ無効でもガード対象外カードは残り、ガード対象カードは消える', async () => {
    // isEnabled が常に false を返す状態を作る。
    const allLinksWhenEnabled = await renderedLinks()
    const gatedPaths = allLinksWhenEnabled.filter((p) => matchGateKey(p) !== null)
    const ungatedPaths = allLinksWhenEnabled.filter((p) => matchGateKey(p) === null)
    // 前提: 対象/対象外が両方存在していないと、この検査は何も見ていないことになる。
    expect(gatedPaths.length).toBeGreaterThan(0)
    expect(ungatedPaths.length).toBeGreaterThan(0)

    disabledKeys = new Set(allLinksWhenEnabled.map((p) => matchGateKey(p)).filter((k): k is string => k !== null))
    const links = await renderedLinks()

    for (const gated of gatedPaths) expect(links).not.toContain(gated)
    for (const ungated of ungatedPaths) expect(links).toContain(ungated)
  })

  it('MY-006: ゲート対応表の前提（シフト3画面の gate_key）', () => {
    expect(matchGateKey(MY_SHIFT)).toBe('FEATURE_SHIFT_ENABLED')
    expect(matchGateKey(MY_SHIFTS)).toBe('FEATURE_SHIFT_ENABLED')
    expect(matchGateKey(SHIFT_AVAILABILITY)).toBe('FEATURE_SHIFT_ENABLED')
  })

  it('MY-007: 全フラグ有効ならシフト希望一覧・既定希望のカードが出る', async () => {
    const links = await renderedLinks()
    expect(links).toContain(MY_SHIFTS)
    expect(links).toContain(SHIFT_AVAILABILITY)
    // 既存の確定シフトカードを取り違えて置換していないことも同時に見る。
    expect(links).toContain(MY_SHIFT)
  })

  it('MY-008: シフトフラグを落とすとシフト3画面だけが消える', async () => {
    disabledKeys = new Set(['FEATURE_SHIFT_ENABLED'])
    const links = await renderedLinks()
    expect(links).not.toContain(MY_SHIFT)
    expect(links).not.toContain(MY_SHIFTS)
    expect(links).not.toContain(SHIFT_AVAILABILITY)
    // 巻き添えで全部消える実装（フィルタの退化）を殺すための対のアサーション。
    expect(links).toContain(RECEIPTS)
    expect(links).toContain(BULK_PAYMENT)
    expect(links).toContain(TOURNAMENT_FEES)
  })

  it('有効な児童のケアリンクだけから子ども別カードを1人1枚表示する', async () => {
    const first = { careRecipientUserId: 101, careRecipientDisplayName: 'Child A', careCategory: 'MINOR', status: 'ACTIVE' } as const
    mockGetMyRecipients.mockResolvedValue({ data: [
      first,
      first,
      { ...first, careRecipientUserId: 202, careRecipientDisplayName: 'Child B' },
      { ...first, careRecipientUserId: 303, status: 'PENDING' },
      { ...first, careRecipientUserId: 404, status: 'REVOKED' },
      { ...first, careRecipientUserId: 505, careCategory: 'ELDERLY' },
    ] })

    const links = await renderedLinks()

    expect(links.filter((href) => href.startsWith('/my/school-attendance/'))).toEqual([
      '/my/school-attendance/101', '/my/school-attendance/202',
    ])
    expect(links).toContain(MY_SHIFT)
  })

  it.each(['FEATURE_FAMILY_CARE_ENABLED', 'FEATURE_EXTENDED_SCOPE_ENABLED'])('%s が無効ならケア対象取得を行わず、既存カードを表示する', async (key) => {
    disabledKeys = new Set([key])

    const links = await renderedLinks()

    expect(matchGateKey('/my/school-attendance/101')).toBe('FEATURE_FAMILY_CARE_ENABLED')
    expect(mockGetMyRecipients).not.toHaveBeenCalled()
    expect(links.some((href) => href.startsWith('/my/school-attendance/'))).toBe(false)
    expect(links).toContain(MY_SHIFT)
  })

  it('ケア対象を取得できない場合はエラーを表示し、既存カードを維持する', async () => {
    mockGetMyRecipients.mockRejectedValue(new Error('unavailable'))

    const wrapper = await mountSuspended(MyPageHub)
    await flushPromises()

    expect(wrapper.find('[data-testid="guardian-school-attendance-error"]').exists()).toBe(true)
    expect(wrapper.findAll('a[href^="/my/school-attendance/"]')).toHaveLength(0)
    expect(wrapper.find(`a[href="${MY_SHIFT}"]`).exists()).toBe(true)
    wrapper.unmount()
  })

  it.each(['closed', 'unknown'] as const)('閉鎖状態 %s ではケア対象の取得をしない', async (state) => {
    closureState = state

    const links = await renderedLinks()

    expect(mockGetMyRecipients).not.toHaveBeenCalled()
    expect(links.some((href) => href.startsWith('/my/school-attendance/'))).toBe(false)
    expect(links).toContain('/my/join-requests')
  })

  // 先行リリース A4-2（CMP-261201-2347）: 範囲外（閉鎖表）のカードは閉鎖中・閉鎖状態が未取得なら出さない。
  it.each(['closed', 'unknown'] as const)('MY-009: 閉鎖状態 %s では閉鎖先のカードが消え、範囲内カードは残る', async (state) => {
    closureState = state
    const links = await renderedLinks()
    // 大会参加費・領収書は閉鎖表に当たる（機能別キーは全 ON のまま）。
    expect(links).not.toContain(TOURNAMENT_FEES)
    expect(links).not.toContain(RECEIPTS)
    expect(links).not.toContain(MY_SHIFT)
    // 範囲内（閉鎖表に無い）のカードは残る（全部消える退化を殺す対のアサーション）。
    expect(links).toContain('/my/join-requests')
  })

  it('MY-010: 閉鎖が開なら閉鎖先のカードも従来どおり出る', async () => {
    closureState = 'open'
    const links = await renderedLinks()
    expect(links).toContain(TOURNAMENT_FEES)
    expect(links).toContain(RECEIPTS)
  })

  // 先行リリース A4-2（AC-1/4/5）: オンボーディングは範囲外。閉鎖中・未取得ではカードを出さず、進捗 API も呼ばない。
  it.each(['closed', 'unknown'] as const)(
    'MY-011: 閉鎖状態 %s ではオンボーディングのカードを出さず、進捗 API を呼ばない',
    async (state) => {
      closureState = state
      const links = await renderedLinks()
      expect(links).not.toContain('/my/onboarding')
      expect(links).toContain('/my/join-requests')
      expect(mockListMyProgresses).not.toHaveBeenCalled()
    },
  )

  it('MY-012: 閉鎖が開ならオンボーディングのカードを出し、進捗 API を呼ぶ', async () => {
    closureState = 'open'
    const links = await renderedLinks()
    expect(links).toContain('/my/onboarding')
    expect(mockListMyProgresses).toHaveBeenCalledTimes(1)
  })
})
