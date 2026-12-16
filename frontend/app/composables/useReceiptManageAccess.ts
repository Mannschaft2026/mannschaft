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
 *
 * `scopeAdmin` は同じ権限応答の `scopeAdmin`（スコープ ADMIN 割当があるか）。`allowed` のときだけ true になり得る。
 * 所属一覧にキャッシュされたロールは別セッションでの降格（ADMIN → RECEIPT_MANAGE 付き DEPUTY_ADMIN）を反映しないため、
 * ADMIN 限定の操作（無効化。CMP-260902-1017）の表示はこちらで判定する。
 */
export type ReceiptManageState = 'idle' | 'loading' | 'allowed' | 'forbidden' | 'error'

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
  const { findMyAffiliation } = useMyAffiliationLookup()
  const state = ref<ReceiptManageState>('idle')
  const scopeAdmin = ref(false)
  /** 最後に始めた判定の通し番号。古い判定の結果で状態を上書きしない。 */
  let latest = 0

  /**
   * 現在スコープで判定し直す。取得失敗は `error` にしたうえで例外を投げ直す（握りつぶさない）。
   */
  async function check(): Promise<ReceiptManageState> {
    const request = ++latest
    const type = scopeType.value
    const id = scopeId.value
    scopeAdmin.value = false
    if (!id || (type !== 'team' && type !== 'organization')) {
      state.value = 'idle'
      return state.value
    }
    state.value = 'loading'
    try {
      // 所属一覧の取得失敗は例外（権限なしに倒さない）。所属していなければ null。
      const slug = (await findMyAffiliation(type, id))?.slug ?? null
      let allowed = false
      let isScopeAdmin = false
      if (slug) {
        const base = type === 'team' ? 'teams' : 'organizations'
        const response = await api<{ data: EffectivePermissions }>(`/api/v1/${base}/${slug}/me/permissions`)
        const data = response.data
        // scopeAdmin を返さない旧 BE では roleName === 'ADMIN' で代用する（useRoleAccess#isScopeAdmin と同じ）
        isScopeAdmin = data.scopeAdmin ?? data.roleName === 'ADMIN'
        allowed = resolveReceiptManage({
          isScopeAdmin,
          roleName: data.roleName,
          permissions: data.permissions ?? [],
        })
      }
      if (request === latest) {
        state.value = allowed ? 'allowed' : 'forbidden'
        scopeAdmin.value = allowed && isScopeAdmin
      }
    }
    catch (error) {
      if (request === latest) state.value = 'error'
      throw error
    }
    return state.value
  }

  return { state: readonly(state), scopeAdmin: readonly(scopeAdmin), check }
}
