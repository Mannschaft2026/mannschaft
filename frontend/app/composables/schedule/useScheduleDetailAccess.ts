import type { ComputedRef, Ref } from 'vue'
import {
  resolveScheduleDetailAccess,
  type ScheduleDetailAccess,
} from '~/utils/scheduleDetailAccess'

/** 予定詳細パネルに表示中の予定のうち、ボタンの判定に要る情報。 */
export interface ScheduleDetailTarget {
  isPersonal: boolean
  /** 予定のスコープ種別（個人予定では使わない）。 */
  scopeType: 'team' | 'organization' | null
  /** 予定のスコープの公開 ID（slug 等。/me/permissions と詳細 API に渡す値）。 */
  scopeId: string
  /** 予定の作成者のユーザー ID（詳細 GET の createdBy）。分からなければ null。 */
  createdById: number | null
}

/** useRoleAccess の戻り値のうち、判定に使う部分。 */
export interface ScheduleRoleSource {
  roleResolved: Ref<boolean>
  roleLoadFailed: Ref<boolean>
  loading: Ref<boolean>
  roleName: Ref<string | null>
  permissions: Ref<string[]>
}

/**
 * 1つのスコープの権限（useRoleAccess）と予定の作成者から、予定詳細のボタンの可否を求める。
 * チーム・組織の予定ページのように、ページがスコープ固定の useRoleAccess を既に持っている場合に使う。
 * 権限の取得中・取得失敗はどのボタンも出さない（CMP-261230-0440 AC-8）。
 */
export function scheduleDetailAccessOf(
  role: ScheduleRoleSource | null,
  target: Pick<ScheduleDetailTarget, 'isPersonal' | 'createdById'>,
  currentUserId: number | null,
): ScheduleDetailAccess {
  return resolveScheduleDetailAccess({
    isPersonal: target.isPersonal,
    resolved: role !== null && role.roleResolved.value && !role.roleLoadFailed.value && !role.loading.value,
    roleName: role?.roleName.value ?? null,
    permissions: role?.permissions.value ?? [],
    createdById: target.createdById,
    currentUserId,
  })
}

/**
 * 予定ごとにスコープが変わる画面（/calendar・ダッシュボードのマイカレンダー）用。
 * 表示中の予定の scopeType/scopeId で、そのスコープの自分の権限を取得して判定する（CMP-261230-0440 AC-7）。
 *
 * useRoleAccess はスコープ種別が固定なので、チーム用と組織用を1つずつ持ち、該当しない側のスコープ ID は
 * 空にする（空なら取得しない）。スコープが変わった瞬間に useRoleAccess が前の権限を捨てるため、
 * 切替後に届く前に前の予定の権限で判定することはない（AC-8）。
 */
export function useScheduleDetailAccess(target: () => ScheduleDetailTarget | null): ComputedRef<ScheduleDetailAccess> {
  const auth = useAuthStore()
  const teamScopeId = computed(() => {
    const t = target()
    return t && !t.isPersonal && t.scopeType === 'team' ? t.scopeId : ''
  })
  const orgScopeId = computed(() => {
    const t = target()
    return t && !t.isPersonal && t.scopeType === 'organization' ? t.scopeId : ''
  })
  const team = useRoleAccess('team', teamScopeId)
  const org = useRoleAccess('organization', orgScopeId)

  onMounted(() => {
    if (teamScopeId.value) void team.loadPermissions()
    if (orgScopeId.value) void org.loadPermissions()
  })

  return computed(() => {
    const t = target()
    if (!t) return scheduleDetailAccessOf(null, { isPersonal: false, createdById: null }, null)
    const role = t.isPersonal
      ? null
      : t.scopeType === 'team' && teamScopeId.value
        ? team
        : t.scopeType === 'organization' && orgScopeId.value
          ? org
          : null
    return scheduleDetailAccessOf(role, t, auth.user?.id ?? null)
  })
}
