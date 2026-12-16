/**
 * CMP-260910-1056 — スコープシェル（組織・チーム）の管理ルート滞在防止。
 *
 * 管理者レンズ OFF、または管理権限が無い状態で管理ルート（参加申請・招待・権限グループ等）に居るとき、
 * ダッシュボードへ差し戻す。従来はシェルの `watch([...])` に immediate が無く、フルロードの URL 直打ちでは
 * 初回描画で発火しなかった（SPA 内遷移だけ差し戻された）。
 *
 * 判定は「ready（シェルと権限の読み込み完了）になった時点で一度」＋以後の変化で行う。
 *
 * ルートミドルウェア（org-role-guard 等）が描画前にこのルートを拒否した（`setRouteDenied`）ときは、シェルが
 * 「見つかりません」（ScopeNotFound）を出しているので、権限不足を理由に差し戻さず、その表示を保つ（CMP-261211-1354。
 * 例: 所属の無い SYSTEM_ADMIN が組織の権限グループへ直リンク）。管理レンズ OFF の差し戻しは従来どおり行う。
 * ready 前は roleName=null で isAdmin=false に見えるため、ここで判定すると正当な管理者を追い返す。
 */

/**
 * 管理タブ key → 必要な権限（admin=ADMIN 限定 / adminOrDeputy=副管理者以上 /
 * scopeAdminOrDeputy=スコープの ADMIN・DEPUTY_ADMIN 割当がある者。SYSTEM_ADMIN 単独は不可）。
 */
export type AdminSegmentRequirement = 'admin' | 'adminOrDeputy' | 'scopeAdminOrDeputy'
export type AdminSegmentPolicy = Readonly<Record<string, AdminSegmentRequirement>>

/**
 * 組織: 招待・参加申請は副管理者以上、権限グループはスコープの ADMIN・DEPUTY_ADMIN（チーム画面の canViewPermissionGroups と
 * 同じ基準。閲覧は副管理者も可、操作は ADMIN 本人だけ。SYSTEM_ADMIN 単独は一覧 API が 403 なので出さない。CMP-261211-1354）、
 * その他（サポーター/機能設定）は管理者のみ。
 */
export const ORG_ADMIN_SEGMENT_POLICY: AdminSegmentPolicy = {
  'invites': 'adminOrDeputy',
  'join-requests': 'adminOrDeputy',
  'permission-groups': 'scopeAdminOrDeputy',
  'supporters': 'admin',
  'modules': 'admin',
}

/**
 * チーム: 管理タブはすべて副管理者以上。
 * 「所属組織」「権限グループ」は別規則（utils/teamAffiliationAccess の shouldLeaveGuardedTeamTab）が担う。
 */
export const TEAM_ADMIN_SEGMENT_POLICY: AdminSegmentPolicy = {
  'invites': 'adminOrDeputy',
  'supporters': 'adminOrDeputy',
  'join-requests': 'adminOrDeputy',
  'modules': 'adminOrDeputy',
}

export interface AdminSegmentGuardInput {
  /** 現在のタブ key。 */
  tab: string
  /** シェルと権限の読み込みが終わって判定してよいか。 */
  ready: boolean
  adminLens: boolean
  isAdmin: boolean
  isAdminOrDeputy: boolean
  /** スコープの ADMIN・DEPUTY_ADMIN 割当があるか（SYSTEM_ADMIN 単独は false）。scopeAdminOrDeputy のタブで使う。 */
  isScopeAdminOrDeputy?: boolean
  /** ルートミドルウェアがこのルートを拒否済み（ScopeNotFound を表示中）か。 */
  routeDenied?: boolean
  policy: AdminSegmentPolicy
}

/** 管理ルートから差し戻すべきか（ready 前は差し戻さない）。 */
export function shouldLeaveAdminSegment(input: AdminSegmentGuardInput): boolean {
  if (!input.ready) return false
  const requirement = input.policy[input.tab]
  if (!requirement) return false
  if (!input.adminLens) return true
  // 拒否済みのルートは「見つかりません」を保つ（権限不足での差し戻しで別の画面へ移さない）
  if (input.routeDenied) return false
  if (requirement === 'scopeAdminOrDeputy') return !input.isScopeAdminOrDeputy
  return requirement === 'admin' ? !input.isAdmin : !input.isAdminOrDeputy
}

export interface UseAdminSegmentGuardOptions {
  tab: () => string
  ready: () => boolean
  adminLens: () => boolean
  isAdmin: () => boolean
  isAdminOrDeputy: () => boolean
  /** スコープの ADMIN・DEPUTY_ADMIN 割当があるか（scopeAdminOrDeputy のタブを使う policy では必須）。 */
  isScopeAdminOrDeputy?: () => boolean
  /** ルートミドルウェアがこのルートを拒否済みか（`useScopeNotFound().isRouteDenied(route.path)`）。 */
  routeDenied?: () => boolean
  policy: AdminSegmentPolicy
  /** 差し戻し（ダッシュボードへの遷移）。 */
  leave: () => void
}

/**
 * 管理ルートの滞在防止を張る。生成時点（フルロードの初回描画を含む）でも判定するため immediate で張るが、
 * ready になるまでは何もしない。ready・タブ・レンズ・権限のいずれが変わっても再判定する。
 */
export function useAdminSegmentGuard(options: UseAdminSegmentGuardOptions): void {
  watch(
    [options.tab, options.ready, options.adminLens, options.isAdmin, options.isAdminOrDeputy,
      () => options.isScopeAdminOrDeputy?.() ?? false, () => options.routeDenied?.() ?? false],
    ([tab, ready, adminLens, isAdmin, isAdminOrDeputy, isScopeAdminOrDeputy, routeDenied]) => {
      if (shouldLeaveAdminSegment({
        tab, ready, adminLens, isAdmin, isAdminOrDeputy, isScopeAdminOrDeputy, routeDenied, policy: options.policy,
      })) {
        options.leave()
      }
    },
    { immediate: true },
  )
}
