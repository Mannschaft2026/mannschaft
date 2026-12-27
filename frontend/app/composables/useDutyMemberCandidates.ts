import type { MemberResponse } from '~/types/member'

export type DutyMemberCandidateStatus = 'loading' | 'ready' | 'error'

/**
 * 当番の担当にできるメンバー（SUPPORTER・GUEST を除く正式メンバー）の取得。
 * 開き直しで要求が重なっても、古い要求の応答は捨てる。
 */
export function useDutyMemberCandidates(teamSlug: string) {
  const { getAllMembers } = useTeamApi()
  const errorReport = useErrorReport()

  const candidates = ref<MemberResponse[]>([])
  const status = ref<DutyMemberCandidateStatus>('loading')
  let seq = 0

  async function load() {
    const current = ++seq
    status.value = 'loading'
    candidates.value = []
    try {
      const res = await getAllMembers(teamSlug)
      if (current !== seq) return
      candidates.value = res.data.filter((m) => m.roleName !== 'SUPPORTER' && m.roleName !== 'GUEST')
      status.value = 'ready'
    } catch (error) {
      if (current !== seq) return
      // 画面には失敗と再試行を出し、原因は報告基盤へ送る
      errorReport.captureQuiet(error, { context: 'duty-member-candidates' })
      status.value = 'error'
    }
  }

  return { candidates, status, load }
}
