import type { GlobalNavItem, SidebarGroup } from '~/types/nav'
import { NAV_GROUP_LABEL_KEYS, NAV_GROUP_ORDER, resolveNavGroup } from '~/constants/navGroups'

/**
 * サイドバー化 Phase1: navSettingsStore.visibleFeatures ＋ 固定/条件付き項目を
 * navGroups 定義でグループ化した SidebarGroup[] へ射影する。
 *
 * 現 default.vue 108-131行のロジック（固定ダッシュボード・代理入力デスク・SYSTEM・同期の
 * 合流条件）を移植する。代理入力業務の導線はSYSTEM_ADMINを除外し、
 * 同意管理・監査は組合のADMIN/DEPUTY_ADMINを対象に表示する。
 * 追加の API 呼び出しは行わない（各ストアは既存プラグイン/認証フローで既にフェッチ済み）。
 *
 * Phase2 AC-21: 受信箱バッジ — 未読件数 inboxStore.inboxCount（layouts/default.vue が既に60秒間隔で
 * fetchSummary() をポーリング済み）を 'inbox' キーの項目に結線する。追加のポーリングは発生しない。
 * チャット未読・TODO残数は、全ページ共通で参照できるグローバルなカウント源が現状存在しない
 * （chatStore/todoStore とも特定ページ限定のフェッチのみ）ため、Phase2 では未結線のまま据え置く。
 *
 * 機能ゲート（CMP-261014-1425）・範囲外の閉鎖（先行リリース A4-2。CMP-261201-2347）: リンク先が route 層の
 * feature-gate ミドルウェアに弾かれる項目（機能別キーが OFF・未取得、閉鎖表に当たり閉鎖中・閉鎖状態が未取得）は出さない。
 * 押すと理由も分からず戻される・閉鎖表示になる導線を作らない（SYSTEM_ADMIN も同様に弾かれるので例外にしない）。
 * 判定は共通部品 `useRouteAvailability().isRouteAvailable` に一本化している（gate_key をここに手書きしない）。
 */
export function useAppNavGroups() {
  const navSettingsStore = useNavSettingsStore()
  const teamStore = useTeamStore()
  const organizationStore = useOrganizationStore()
  const authStore = useAuthStore()
  const syncStore = useSyncStore()
  const inboxStore = useInboxStore()
  const { filterAvailable, isRouteAvailable } = useRouteAvailability()

  /** NEIGHBORHOOD/CONDO テンプレートかつ DEPUTY_ADMIN 以上のチームが1つでもあれば表示 */
  const showProxyDeskNav = computed(
    () =>
      !authStore.isSystemAdmin &&
      teamStore.myTeams.some(
        (team) =>
          (team.template === 'NEIGHBORHOOD' || team.template === 'CONDO') &&
          (team.role === 'ADMIN' || team.role === 'DEPUTY_ADMIN'),
      ),
  )

  const showProxyAdminNav = computed(
    () =>
      !authStore.isSystemAdmin &&
      organizationStore.myOrganizations.some(
        (org) => org.role === 'ADMIN' || org.role === 'DEPUTY_ADMIN',
      ),
  )

  /** 未解決コンフリクトがある場合のみ「同期」ナビを表示 */
  const showSyncNav = computed(() => syncStore.hasConflicts)

  /** 固定＋動的＋条件付き項目をこの順で合流させたフラットな配列 */
  const items = computed<GlobalNavItem[]>(() => {
    const list: GlobalNavItem[] = []

    // 固定: ダッシュボード（先頭・home グループ）
    list.push({
      key: 'dashboard',
      labelKey: 'global_nav.item.dashboard',
      icon: 'pi pi-home',
      path: '/dashboard',
    })
    list.push({ key: 'member-qr', labelKey: 'loyalty.memberQr.title', icon: 'pi pi-qrcode', path: '/my/member-qr' })
    if (isRouteAvailable('/my/team-point-requests')) {
      list.push({ key: 'team-point-requests', labelKey: 'loyalty.requests.title', icon: 'pi pi-ticket', path: '/my/team-point-requests' })
    }
    // F06.4.1 個人の頑張り記録（PR-4 で導線を有効化）。
    list.push({ key: 'effort-records', labelKey: 'effort.title', icon: 'pi pi-chart-line', path: '/my/effort-records' })

    // ナビ設定ストアの表示項目（BE 側で表示順ソート済み。配列順をそのまま尊重する）
    for (const feature of navSettingsStore.visibleFeatures) {
      list.push({
        key: feature.key,
        labelKey: feature.labelKey,
        icon: feature.icon,
        path: feature.path,
        // Phase2 AC-21: 受信箱のみ既存のグローバルポーリング元（inboxStore）と結線する
        badgeCount: feature.key === 'inbox' ? inboxStore.inboxCount : undefined,
      })
    }

    // 代理入力デスク（NEIGHBORHOOD/CONDO かつ DEPUTY_ADMIN 以上のみ）
    if (showProxyDeskNav.value) {
      list.push({
        key: 'proxy-desk',
        labelKey: 'proxy.title',
        icon: 'pi pi-tablet',
        path: '/admin/proxy-desk',
        variant: 'admin',
      })
    }

    if (showProxyAdminNav.value) {
      list.push({
        key: 'proxy-consents',
        labelKey: 'proxy.admin.consentsTitle',
        icon: 'pi pi-file-check',
        path: '/admin/proxy/consents',
        variant: 'admin',
      })
      list.push({
        key: 'proxy-records',
        labelKey: 'proxy.record.title',
        icon: 'pi pi-history',
        path: '/admin/proxy/records',
        variant: 'admin',
      })
    }

    // SYSTEM（システム管理者のみ）
    if (authStore.isSystemAdmin) {
      list.push({
        key: 'system-admin',
        labelKey: 'global_nav.item.systemAdmin',
        icon: 'pi pi-shield',
        path: '/system-admin',
        variant: 'admin',
      })
    }

    // 同期（未解決コンフリクトがある場合のみ・件数バッジ付き）
    if (showSyncNav.value && isRouteAvailable('/sync/conflicts')) {
      list.push({
        key: 'sync',
        labelKey: 'sync.nav_label',
        icon: 'pi pi-sync',
        path: '/sync/conflicts',
        badgeCount: syncStore.conflictCount,
      })
    }

    return filterAvailable(list, item => item.path)
  })

  /** グループ見出し順に振り分け。空グループは出力から除外する */
  const groups = computed<SidebarGroup[]>(() => {
    const byGroup = new Map<string, GlobalNavItem[]>()
    for (const item of items.value) {
      const groupKey = resolveNavGroup(item.key)
      const bucket = byGroup.get(groupKey)
      if (bucket) {
        bucket.push(item)
      } else {
        byGroup.set(groupKey, [item])
      }
    }

    return NAV_GROUP_ORDER.filter((groupKey) => (byGroup.get(groupKey)?.length ?? 0) > 0).map(
      (groupKey) => ({
        key: groupKey,
        labelKey: NAV_GROUP_LABEL_KEYS[groupKey],
        items: byGroup.get(groupKey) ?? [],
      }),
    )
  })

  /** 現在ルートが完全一致しているか判定するための全パス一覧（default.vue の allNavPaths と同義） */
  const allPaths = computed(() => items.value.map((item) => item.path))

  return { groups, items, allPaths, showProxyDeskNav, showProxyAdminNav, showSyncNav }
}
