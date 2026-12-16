/**
 * 自分の所属一覧（/api/v1/me/teams・/api/v1/me/organizations）から、数値 ID のスコープを引く。
 *
 * 横断ルート（/admin/*）の入口ガードと権限確認が共有する。取得の失敗は例外にし、
 * 「所属なし（＝権限なし）」と区別する（失敗を権限なしに倒して利用者を追い出さない）。
 *
 * - 読み込み済みの一覧に対象があればそれを返す（API 往復なし）
 * - 無ければ取り直す（所属直後・別タブでの変更で古い一覧を持っている場合）
 * - 自分の取得が後から始まった別の取得に追い越されると、成功しても一覧へは後発の結果が後から入る。
 *   後発の完了を待って読み直し、それでも無ければ自分で取り直す（追い越しを「所属なし」と誤判定しない）
 */
export interface MyAffiliation {
  slug: string
  role: string
}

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

export function useMyAffiliationLookup() {
  const teamStore = useTeamStore()
  const organizationStore = useOrganizationStore()

  /**
   * 所属していれば slug とロールを、所属していなければ null を返す。所属一覧の取得に失敗したら例外を投げる。
   */
  async function findMyAffiliation(type: 'team' | 'organization', id: string): Promise<MyAffiliation | null> {
    const source = type === 'team'
      ? {
          find: () => teamStore.myTeams.find(team => String(team.id) === id),
          fetch: () => teamStore.fetchMyTeamsShared(),
          requestId: () => teamStore.fetchRequestId,
          loading: () => teamStore.loading,
        }
      : {
          find: () => organizationStore.myOrganizations.find(org => String(org.id) === id),
          fetch: () => organizationStore.fetchMyOrganizationsWithResult(),
          requestId: () => organizationStore.fetchRequestId,
          loading: () => organizationStore.loading,
        }
    const toAffiliation = (found: { slug: string, role: string } | undefined) =>
      found ? { slug: found.slug, role: found.role } : null
    const cached = source.find()
    if (cached) return toAffiliation(cached)
    for (let attempt = 0; attempt < MAX_AFFILIATION_ATTEMPTS; attempt++) {
      const pending = source.fetch()
      const ownRequestId = source.requestId()
      const result = await pending
      if (!result.ok) throw result.error
      if (source.requestId() === ownRequestId) return toAffiliation(source.find())
      await waitUntil(() => !source.loading())
      const adopted = source.find()
      if (adopted) return toAffiliation(adopted)
    }
    throw new Error('所属一覧の取得が他の取得と競合し続けたため、所属を確認できませんでした')
  }

  return { findMyAffiliation }
}
