import { resolveReceiptManage } from '~/utils/receiptAccess'

/**
 * 横断ルート（/admin/receipts）で、現在スコープの領収書を管理できるかを判定する（CMP-261208-1107）。
 *
 * 現在スコープ（useScopeStore）は数値 ID だが、権限 API `/api/v1/{teams|organizations}/{slug}/me/permissions` は
 * slug でしか解決できない。所属一覧（/api/v1/me/teams・/api/v1/me/organizations）が持つ slug を引いてから問い合わせる。
 *
 * 状態:
 *  - `idle`      … 判定対象外（個人スコープ・スコープ未確定）
 *  - `loading`   … 判定中
 *  - `allowed`   … ADMIN、または RECEIPT_MANAGE を委譲された DEPUTY_ADMIN
 *  - `forbidden` … 上記以外（所属一覧に無いスコープも含む）
 *  - `error`     … 所属一覧または権限の取得に失敗（権限なしには倒さない。呼び出し元へ例外を返す）
 */
export type ReceiptManageState = 'idle' | 'loading' | 'allowed' | 'forbidden' | 'error'

/** 所属一覧の取得が他の取得に追い越されたときに取り直す上限。 */
const MAX_AFFILIATION_ATTEMPTS = 3

/** 条件が真になるまで待つ（リアクティブな値の変化で再評価する）。 */
function waitUntil(condition: () => boolean): Promise<void> {
  if (condition()) return Promise.resolve()
  return new Promise((resolve) => {
    const stop = watch(condition, (value) => {
      if (!value) return
      stop()
      resolve()
    })
  })
}

interface EffectivePermissions {
  roleName: string | null
  permissions: string[]
  scopeAdmin?: boolean
}

export function useReceiptManageAccess(
  scopeType: Ref<string> | ComputedRef<string>,
  scopeId: Ref<string> | ComputedRef<string>,
) {
  const api = useApi()
  const teamStore = useTeamStore()
  const organizationStore = useOrganizationStore()
  const state = ref<ReceiptManageState>('idle')
  /** 最後に始めた判定の通し番号。古い判定の結果で状態を上書きしない。 */
  let latest = 0

  /**
   * 所属一覧から現在スコープの slug を引く。読み込み済みの一覧に現在スコープが無ければ取り直す
   * （所属直後・別タブでの変更で古い一覧を持っている場合に、権限なしと誤判定しない）。
   * 所属一覧の取得に失敗したら例外を投げる（「所属なし＝権限なし」に倒さない）。
   */
  async function resolveSlug(type: 'team' | 'organization', id: string): Promise<string | null> {
    const source = type === 'team'
      ? {
          find: () => teamStore.myTeams.find(team => String(team.id) === id)?.slug,
          fetch: () => teamStore.fetchMyTeamsWithResult(),
          requestId: () => teamStore.fetchRequestId,
          loading: () => teamStore.loading,
        }
      : {
          find: () => organizationStore.myOrganizations.find(org => String(org.id) === id)?.slug,
          fetch: () => organizationStore.fetchMyOrganizationsWithResult(),
          requestId: () => organizationStore.fetchRequestId,
          loading: () => organizationStore.loading,
        }
    const cached = source.find()
    if (cached) return cached
    // 自分の取得が後から始まった別の取得（画面の入口ガード等）に追い越されると、成功しても一覧へは
    // 後発の結果が入る。後発の完了を待って読み直し、それでも無ければ自分で取り直す（追い越しを権限なしと誤判定しない）。
    for (let attempt = 0; attempt < MAX_AFFILIATION_ATTEMPTS; attempt++) {
      const pending = source.fetch()
      const ownRequestId = source.requestId()
      const result = await pending
      if (!result.ok) throw result.error
      if (source.requestId() === ownRequestId) return source.find() ?? null
      await waitUntil(() => !source.loading())
      const adopted = source.find()
      if (adopted) return adopted
    }
    throw new Error('所属一覧の取得が他の取得と競合し続けたため、権限を確認できませんでした')
  }

  /**
   * 現在スコープで判定し直す。取得失敗は `error` にしたうえで例外を投げ直す（握りつぶさない）。
   */
  async function check(): Promise<ReceiptManageState> {
    const request = ++latest
    const type = scopeType.value
    const id = scopeId.value
    if (!id || (type !== 'team' && type !== 'organization')) {
      state.value = 'idle'
      return state.value
    }
    state.value = 'loading'
    try {
      const slug = await resolveSlug(type, id)
      let allowed = false
      if (slug) {
        const base = type === 'team' ? 'teams' : 'organizations'
        const response = await api<{ data: EffectivePermissions }>(`/api/v1/${base}/${slug}/me/permissions`)
        const data = response.data
        allowed = resolveReceiptManage({
          // scopeAdmin を返さない旧 BE では roleName === 'ADMIN' で代用する（useRoleAccess#isScopeAdmin と同じ）
          isScopeAdmin: data.scopeAdmin ?? data.roleName === 'ADMIN',
          roleName: data.roleName,
          permissions: data.permissions ?? [],
        })
      }
      if (request === latest) state.value = allowed ? 'allowed' : 'forbidden'
    }
    catch (error) {
      if (request === latest) state.value = 'error'
      throw error
    }
    return state.value
  }

  return { state: readonly(state), check }
}
