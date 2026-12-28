import { isScopeNotFound } from '~/utils/loadError'
import { navigationSupersededChecker } from '~/utils/navigationGeneration'

/**
 * 確認通知の管理画面を、BE と同じ ADMIN / SEND_NOTIFICATION 境界で保護する。
 *
 * 拒否は FRONTEND_CODING_CONVENTION §12「スコープ子ページの 403/404 は『見つかりません』に寄せる」に従い、
 * トースト・リダイレクト・全画面エラーを出さず `setRouteDenied` でルートを拒否する（CMP-261124-0159 PR-F2d）。
 * チーム／組織シェルがそのパスで子ページを描画せず、共通の ScopeNotFound を出す。
 *  - 権限情報の 403/404（非所属の非公開スコープ・不存在 slug）→ 拒否
 *  - 権限なし（canManageConfirmable でない。値は BE の /me/permissions.canManageConfirmable〔送信の門と同じ〕、旧 BE は代用の式。CMP-261020-1531）→ 拒否
 *  - 取得失敗（5xx・通信断）→ 従来どおり 503 のフルページエラー（権限なしに誤倒さない）
 *  - 許可 → 同じパスの以前の拒否を解除
 *  - 応答待ちの間に別の遷移が始まった → 何もしない（失効した判定で共有の拒否状態を書き換えない・503 を出さない）
 */
export default defineNuxtRouteMiddleware(async (to) => {
  if (import.meta.server) return

  const slug = String(to.params.slug ?? '')
  if (!slug) return

  const scopeType = to.path.startsWith('/organizations/') ? 'organization' : 'team'
  const access = useRoleAccess(scopeType, slug)
  const { setRouteDenied } = useScopeNotFound()
  const superseded = navigationSupersededChecker(useNuxtApp(), to)
  const result = await access.loadPermissions()
  if (superseded()) return

  if (!result.ok) {
    if (isScopeNotFound(result.error)) {
      setRouteDenied(to.path, true)
      return
    }
    throw createError({ statusCode: 503, statusMessage: 'Service Unavailable', fatal: true })
  }

  // main（#5455）で ADMIN / SEND_NOTIFICATION の判定は useRoleAccess.canManageConfirmable に集約された。拒否は setRouteDenied で親シェルへ伝える。
  setRouteDenied(to.path, !access.canManageConfirmable.value)
})
