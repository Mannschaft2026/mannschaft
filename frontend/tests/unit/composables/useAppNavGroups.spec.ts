/**
 * useAppNavGroups のユニットテスト — サイドバー化 Phase1
 *
 * 受け入れ条件:
 * - AC4: navSettingsStore.visibleFeatures 全件がいずれかのグループに出力される（射影の網羅）
 * - AC6: navGroups 定義に無い未知キーは「その他」グループへフォールバックする
 * - AC7: 表示項目が空でも空配列を返し例外を投げない
 * - AC8: 代理入力デスクは NEIGHBORHOOD/CONDO × DEPUTY_ADMIN 以上の場合のみ表示される
 * - AC9: SYSTEM は isSystemAdmin の場合のみ表示される
 * - AC10: 同期は syncStore.hasConflicts の場合のみ、conflictCount 付きで表示される
 * - AC16: 空グループは出力から除外される
 * - CMP-261014-1425: 機能ゲート（GATE_ROUTE_MAP）の対象パスへの項目は、そのフラグが ON のときだけ出す
 *   （OFF・未取得は出さない。route 層の feature-gate ミドルウェアが弾くページへの導線を作らない）
 */
import { describe, it, expect, beforeEach } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import { useAppNavGroups } from '~/composables/useAppNavGroups'
import { useNavSettingsStore } from '~/stores/useNavSettingsStore'
import { useTeamStore } from '~/stores/useTeamStore'
import { useAuthStore } from '~/stores/useAuthStore'
import { useSyncStore } from '~/stores/useSyncStore'
import { useInboxStore } from '~/stores/useInboxStore'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import { useFeatureFlagStore } from '~/stores/featureFlags'
import { GATE_ROUTE_MAP } from '~/constants/featureGates'
import type { NavFeatureItem } from '~/types/nav'

/** 既存の各 AC は機能ゲートと無関係なので、全ゲートを ON にした状態で検証する。 */
function enableAllGates() {
  useFeatureFlagStore().flags = Object.fromEntries(Object.keys(GATE_ROUTE_MAP).map(key => [key, true]))
  // 先行リリースの閉鎖（A4-2）も開にする。閉鎖中・未取得の挙動は専用の describe で検証する。
  useFeatureFlagStore().closureState = 'open'
}

function makeFeature(overrides: Partial<NavFeatureItem> = {}): NavFeatureItem {
  return {
    key: 'todo',
    labelKey: 'nav.todo',
    icon: 'pi pi-check',
    path: '/todos',
    fixed: false,
    sortOrder: 10,
    mobileVisible: true,
    visible: true,
    ...overrides,
  }
}

describe('useAppNavGroups', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    enableAllGates()
  })

  describe('CMP-261014-1425: 機能ゲートが閉じている機能の導線は出さない', () => {
    const shiftFeatures = () => [
      makeFeature({ key: 'shift-management', labelKey: 'nav.shiftManagement', path: '/shift' }),
      makeFeature({ key: 'my-shift', labelKey: 'nav.myShift', path: '/my/shift' }),
      makeFeature({ key: 'todo', path: '/todos' }),
    ]
    const keys = (groups: { items: { key: string }[] }[]) => groups.flatMap(g => g.items.map(i => i.key))

    it('シフトのフラグが OFF ならシフト管理・マイシフトは出ず、ゲート対象外の項目は出る', () => {
      useFeatureFlagStore().flags = { ...useFeatureFlagStore().flags, FEATURE_SHIFT_ENABLED: false }
      useNavSettingsStore().features = shiftFeatures()

      const result = keys(useAppNavGroups().groups.value)
      expect(result).not.toContain('shift-management')
      expect(result).not.toContain('my-shift')
      expect(result).toContain('todo')
      expect(result).toContain('dashboard')
    })

    it('シフトのフラグが未取得（キー無し）なら fail-closed で出さない', () => {
      useFeatureFlagStore().flags = {}
      useNavSettingsStore().features = shiftFeatures()

      const result = keys(useAppNavGroups().groups.value)
      expect(result).not.toContain('shift-management')
      expect(result).not.toContain('my-shift')
      expect(result).toContain('todo')
    })

    it('シフトのフラグが ON ならシフト管理・マイシフトが出る', () => {
      useNavSettingsStore().features = shiftFeatures()

      const result = keys(useAppNavGroups().groups.value)
      expect(result).toContain('shift-management')
      expect(result).toContain('my-shift')
    })

    it('SYSTEM_ADMIN でもフラグ OFF なら出さない（route 層と同じく管理者も弾かれるため）', () => {
      const authStore = useAuthStore()
      // @ts-expect-error テスト用に最小ユーザーstateを代入
      authStore.user = { id: 1, systemRole: 'SYSTEM_ADMIN' }
      useFeatureFlagStore().flags = { ...useFeatureFlagStore().flags, FEATURE_SHIFT_ENABLED: false }
      useNavSettingsStore().features = shiftFeatures()

      const result = keys(useAppNavGroups().groups.value)
      expect(result).not.toContain('shift-management')
      expect(result).not.toContain('my-shift')
      expect(result).toContain('system-admin')
    })

    it('フラグを後から ON にすると導線が現れる（取得完了に追従する）', () => {
      useFeatureFlagStore().flags = {}
      useNavSettingsStore().features = shiftFeatures()
      const { groups } = useAppNavGroups()
      expect(keys(groups.value)).not.toContain('my-shift')

      enableAllGates()
      expect(keys(groups.value)).toContain('my-shift')
    })
  })

  // 先行リリース A4-2（CMP-261201-2347）: 閉鎖表に当たる項目は閉鎖中・閉鎖状態が未取得なら出さない。
  describe('先行リリース A4-2: 範囲外（閉鎖表）への導線は閉鎖中・未取得なら出さない', () => {
    const features = () => [
      makeFeature({ key: 'charts', labelKey: 'nav.charts', path: '/my/charts' }),
      makeFeature({ key: 'todo', path: '/todos' }),
    ]
    const keys = (groups: { items: { key: string }[] }[]) => groups.flatMap(g => g.items.map(i => i.key))

    it.each(['closed', 'unknown'] as const)('閉鎖状態 %s では閉鎖先の項目を出さず、範囲内の項目は出す', (state) => {
      useFeatureFlagStore().closureState = state
      useNavSettingsStore().features = features()
      const result = keys(useAppNavGroups().groups.value)
      expect(result).not.toContain('charts')
      expect(result).toContain('todo')
      expect(result).toContain('dashboard')
    })

    it('閉鎖が開なら閉鎖先の項目も出し、状態の確定に追従する', () => {
      useFeatureFlagStore().closureState = 'unknown'
      useNavSettingsStore().features = features()
      const { groups } = useAppNavGroups()
      expect(keys(groups.value)).not.toContain('charts')
      useFeatureFlagStore().closureState = 'open'
      expect(keys(groups.value)).toContain('charts')
    })
  })

  describe('AC4: visibleFeatures 全件がいずれかのグループに出る（射影の網羅）', () => {
    it('nav_features マスタ相当の全 key が groups のいずれかに含まれる', () => {
      const navSettingsStore = useNavSettingsStore()
      const allKeys = [
        'calendar',
        'settings',
        'todo',
        'shift-management',
        'timeline',
        'chat',
        'my-shift',
        'my-page',
        'qa',
        'villages',
        'blog',
        'reservations',
        'wallet',
        'inbox',
        'market',
        'jobs',
        'matching',
        'my-files',
      ]
      navSettingsStore.features = allKeys.map((key) =>
        makeFeature({ key, path: `/${key}`, visible: true }),
      )

      const { groups } = useAppNavGroups()
      const groupedKeys = groups.value.flatMap((g) => g.items.map((i) => i.key))

      // 固定のダッシュボードを含め、visibleFeatures 全件が漏れなくいずれかのグループに出力される
      expect(groupedKeys).toContain('dashboard')
      for (const key of allKeys) {
        expect(groupedKeys).toContain(key)
      }
    })

    it('visible=false の項目は出力に含まれない', () => {
      const navSettingsStore = useNavSettingsStore()
      navSettingsStore.features = [
        makeFeature({ key: 'todo', visible: true }),
        makeFeature({ key: 'chat', visible: false }),
      ]

      const { groups } = useAppNavGroups()
      const groupedKeys = groups.value.flatMap((g) => g.items.map((i) => i.key))
      expect(groupedKeys).toContain('todo')
      expect(groupedKeys).not.toContain('chat')
    })
  })

  describe('AC6: 未知キーは「その他」グループへフォールバックする', () => {
    it('navGroups 定義に無い key は other グループに入る（項目消失しない）', () => {
      const navSettingsStore = useNavSettingsStore()
      navSettingsStore.features = [makeFeature({ key: 'brand-new-unmapped-feature', path: '/new' })]

      const { groups } = useAppNavGroups()
      const otherGroup = groups.value.find((g) => g.key === 'other')
      expect(otherGroup).toBeDefined()
      expect(otherGroup?.items.map((i) => i.key)).toContain('brand-new-unmapped-feature')
    })
  })

  describe('AC7 / AC16: 表示項目が空でも例外を投げず、空グループを出力しない', () => {
    it('visibleFeatures が空でも本人用の固定導線を保ち、例外を投げない', () => {
      const navSettingsStore = useNavSettingsStore()
      navSettingsStore.features = []

      let groups: ReturnType<typeof useAppNavGroups>['groups']
      expect(() => {
        groups = useAppNavGroups().groups
      }).not.toThrow()

      // dashboard は固定項目として必ず home グループに1件だけ出力される
      expect(groups!.value.length).toBeGreaterThan(0)
      const nonEmptyGroups = groups!.value.every((g) => g.items.length > 0)
      expect(nonEmptyGroups).toBe(true)

      const homeGroup = groups!.value.find((g) => g.key === 'home')
      expect(homeGroup?.items.map((i) => i.key)).toEqual(['dashboard'])

      // 条件付き項目（proxy-desk/system-admin/sync）を出す条件が全て false のため
      // living/work/admin/other は出さず、本人用の会員QR・申請は常設する
      expect(groups!.value.map((g) => g.key)).toEqual(['home', 'account'])
      const accountGroup = groups!.value.find((g) => g.key === 'account')
      expect(accountGroup?.items.map((i) => i.key)).toEqual(['member-qr', 'team-point-requests', 'effort-records'])
    })
  })

  describe('AC8: 代理入力デスク — NEIGHBORHOOD/CONDO × DEPUTY_ADMIN 以上でのみ表示', () => {
    it('NEIGHBORHOOD テンプレート×DEPUTY_ADMIN のチームがあれば表示される（admin グループ）', () => {
      const teamStore = useTeamStore()
      teamStore.myTeams = [
        {
          id: 1,
          slug: 't1',
          name: 'T1',
          nickname1: null,
          iconUrl: null,
          role: 'DEPUTY_ADMIN',
          template: 'NEIGHBORHOOD',
          memberCount: 1,
        },
      ]

      const { groups, showProxyDeskNav } = useAppNavGroups()
      expect(showProxyDeskNav.value).toBe(true)
      const adminGroup = groups.value.find((g) => g.key === 'admin')
      expect(adminGroup?.items.map((i) => i.key)).toContain('proxy-desk')
    })

    it('CONDO テンプレート×MEMBER のみのチームでは表示されない（境界: DEPUTY_ADMIN未満）', () => {
      const teamStore = useTeamStore()
      teamStore.myTeams = [
        {
          id: 1,
          slug: 't1',
          name: 'T1',
          nickname1: null,
          iconUrl: null,
          role: 'MEMBER',
          template: 'CONDO',
          memberCount: 1,
        },
      ]

      const { groups, showProxyDeskNav } = useAppNavGroups()
      expect(showProxyDeskNav.value).toBe(false)
      const groupedKeys = groups.value.flatMap((g) => g.items.map((i) => i.key))
      expect(groupedKeys).not.toContain('proxy-desk')
    })

    it('テンプレートが NEIGHBORHOOD/CONDO 以外なら ADMIN でも表示されない', () => {
      const teamStore = useTeamStore()
      teamStore.myTeams = [
        {
          id: 1,
          slug: 't1',
          name: 'T1',
          nickname1: null,
          iconUrl: null,
          role: 'ADMIN',
          template: 'SPORTS_CLUB',
          memberCount: 1,
        },
      ]

      const { showProxyDeskNav } = useAppNavGroups()
      expect(showProxyDeskNav.value).toBe(false)
    })
  })

  describe('AC9: SYSTEM — isSystemAdmin の場合のみ表示', () => {
    it('SYSTEM_ADMINは組合ADMIN兼任でも代理入力業務導線を持たずSYSTEM導線を維持する', () => {
      const authStore = useAuthStore()
      // @ts-expect-error テスト用に最小ユーザーstateを代入
      authStore.user = { id: 1, systemRole: 'SYSTEM_ADMIN' }
      useTeamStore().myTeams = [
        {
          id: 1,
          slug: 't1',
          name: 'T1',
          nickname1: null,
          iconUrl: null,
          role: 'ADMIN',
          template: 'CONDO',
          memberCount: 1,
        },
      ]
      useOrganizationStore().myOrganizations = [
        {
          id: 10,
          slug: 'o1',
          name: 'O1',
          nickname1: null,
          iconUrl: null,
          role: 'ADMIN',
          orgType: 'ASSOCIATION',
          memberCount: 1,
        },
      ]

      const { items } = useAppNavGroups()

      expect(items.value.map((item) => item.key)).not.toContain('proxy-desk')
      expect(items.value.map((item) => item.key)).not.toContain('proxy-consents')
      expect(items.value.map((item) => item.key)).not.toContain('proxy-records')
      expect(items.value.find((item) => item.key === 'system-admin')?.path).toBe('/system-admin')
    })

    it('自組合DEPUTY_ADMINには同意管理と監査の正本パスが表示される', () => {
      useOrganizationStore().myOrganizations = [
        {
          id: 10,
          slug: 'o1',
          name: 'O1',
          nickname1: null,
          iconUrl: null,
          role: 'DEPUTY_ADMIN',
          orgType: 'ASSOCIATION',
          memberCount: 1,
        },
      ]

      const { items } = useAppNavGroups()

      expect(items.value.find((item) => item.key === 'proxy-consents')?.path).toBe(
        '/admin/proxy/consents',
      )
      expect(items.value.find((item) => item.key === 'proxy-records')?.path).toBe(
        '/admin/proxy/records',
      )
    })
    it('systemRole=SYSTEM_ADMIN のとき SYSTEM が admin グループに出る', () => {
      const authStore = useAuthStore()
      // @ts-expect-error テスト用に private相当のstateへ直接代入
      authStore.user = { id: 1, systemRole: 'SYSTEM_ADMIN' }

      const { groups } = useAppNavGroups()
      const adminGroup = groups.value.find((g) => g.key === 'admin')
      expect(adminGroup?.items.map((i) => i.key)).toContain('system-admin')
    })

    it('systemRole が無ければ SYSTEM は出ない', () => {
      const { groups } = useAppNavGroups()
      const groupedKeys = groups.value.flatMap((g) => g.items.map((i) => i.key))
      expect(groupedKeys).not.toContain('system-admin')
    })
  })

  describe('AC10: 同期 — hasConflicts の場合のみ conflictCount 付きで表示', () => {
    it('コンフリクトがあれば sync 項目が badgeCount=件数 付きで account グループに出る', () => {
      const syncStore = useSyncStore()
      syncStore.conflicts = [
        { clientId: 'c1', path: '/a', message: 'x' },
        { clientId: 'c2', path: '/b', message: 'y' },
      ]

      const { groups, showSyncNav } = useAppNavGroups()
      expect(showSyncNav.value).toBe(true)
      const accountGroup = groups.value.find((g) => g.key === 'account')
      const syncItem = accountGroup?.items.find((i) => i.key === 'sync')
      expect(syncItem).toBeDefined()
      expect(syncItem?.badgeCount).toBe(2)
    })

    it('コンフリクトが無ければ sync 項目は出ない', () => {
      const { groups, showSyncNav } = useAppNavGroups()
      expect(showSyncNav.value).toBe(false)
      const groupedKeys = groups.value.flatMap((g) => g.items.map((i) => i.key))
      expect(groupedKeys).not.toContain('sync')
    })
  })

  describe('Phase2 AC-21: 受信箱バッジ — inboxStore.inboxCount が inbox 項目の badgeCount に結線される', () => {
    it('未読数（summaryByState.UNREAD）が inbox 項目の badgeCount に反映される', () => {
      const navSettingsStore = useNavSettingsStore()
      navSettingsStore.features = [makeFeature({ key: 'inbox', path: '/inbox' })]
      const inboxStore = useInboxStore()
      inboxStore.summaryByState = { UNREAD: 7, READ: 3 }

      const { groups } = useAppNavGroups()
      const groupedItems = groups.value.flatMap((g) => g.items)
      const inboxItem = groupedItems.find((i) => i.key === 'inbox')
      expect(inboxItem?.badgeCount).toBe(7)
    })

    it('件数0のときは badgeCount が undefined 相当になり、他項目は影響を受けない', () => {
      const navSettingsStore = useNavSettingsStore()
      navSettingsStore.features = [
        makeFeature({ key: 'inbox', path: '/inbox' }),
        makeFeature({ key: 'todo', path: '/todos' }),
      ]

      const { groups } = useAppNavGroups()
      const groupedItems = groups.value.flatMap((g) => g.items)
      const inboxItem = groupedItems.find((i) => i.key === 'inbox')
      const todoItem = groupedItems.find((i) => i.key === 'todo')
      expect(inboxItem?.badgeCount).toBe(0)
      expect(todoItem?.badgeCount).toBeUndefined()
    })
  })
})
