/**
 * メンバー一覧（親）から、割当ダイアログの対象を引く（チーム・組織の members 画面で共通。陣 A4-7 T8a。
 * CMP-261217-2355）。
 *
 * 不変条件: 「対象の行が一覧から消えた」と判定するのは、一覧の取得に成功しているときだけ。取得中・取得失敗の間は
 * 判定できないので、最後に引けた行（無ければクリックした行）を対象のままにする。
 */
export interface PermissionGroupTarget {
  userId: number
  displayName: string
  roleName: string
  permissionGroups?: { id: number, name: string }[] | null
  listPage?: { page: number, size: number }
}

export interface MemberListSource {
  readonly loading: boolean
  readonly loadFailed: boolean
  refresh: () => Promise<void>
  refreshAfterWrite: (userId: number) => Promise<void>
  permissionGroupTargetOf: (userId: number) => PermissionGroupTarget | null
}

export function usePermissionGroupTarget(
  table: Readonly<Ref<MemberListSource | null>>,
  clicked: Readonly<Ref<PermissionGroupTarget | null>>,
) {
  // 行の参照は一覧の中身だけに追従させる（取得状態の変化で新しい対象を作らない）。
  const row = computed(() => clicked.value
    ? table.value?.permissionGroupTargetOf(clicked.value.userId) ?? null
    : null)
  const listReady = computed(() => !!table.value && !table.value.loading && !table.value.loadFailed)
  let last: PermissionGroupTarget | null = null
  const target = computed(() => {
    const wanted = clicked.value
    if (!wanted) return null
    if (row.value) {
      last = row.value
      return row.value
    }
    if (listReady.value) return null
    return last?.userId === wanted.userId ? last : wanted
  })
  return {
    target,
    missing: computed(() => !!clicked.value && !target.value),
    sourceFailed: computed(() => !!table.value?.loadFailed),
  }
}
