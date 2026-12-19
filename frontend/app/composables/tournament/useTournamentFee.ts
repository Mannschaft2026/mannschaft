// 大会参加費管理 composable（F08.7.1 §6）
import type { components } from '~/types/generated/index'

type TournamentFeeResponse = components['schemas']['TournamentFeeResponse']
type CreateTournamentFeeRequest = components['schemas']['CreateTournamentFeeRequest']
type CheckoutResponse = components['schemas']['CheckoutResponse']

export function useTournamentFee(orgId: string, tournamentId: number) {
  const api = useApi()
  const base = `/api/v1/organizations/${orgId}/tournaments/${tournamentId}/fees`

  /** 参加費一覧取得（主催者ADMIN向け）*/
  async function listFees(teamId?: string): Promise<TournamentFeeResponse[]> {
    const res = await api<{ data: TournamentFeeResponse[] }>(teamId ? `${base}/teams/${teamId}` : base)
    return res.data ?? []
  }

  /** 参加費作成（主催者ADMIN）*/
  async function createFee(req: CreateTournamentFeeRequest): Promise<TournamentFeeResponse> {
    const res = await api<{ data: TournamentFeeResponse }>(base, {
      method: 'POST',
      body: req,
    })
    return res.data!
  }

  /** 参加費削除（主催者ADMIN）*/
  async function deleteFee(feeId: string): Promise<void> {
    await api(`${base}/${feeId}`, { method: 'DELETE' })
  }

  /**
   * チームが参加費を支払う（Stripe Checkout または MANUAL）
   * checkoutUrl が空でない場合は Stripe Checkout、空の場合は MANUAL として扱う
   */
  async function checkout(feeId: string, teamId: string, approvalId: string, idempotencyKey: string): Promise<CheckoutResponse> {
    const res = await api<{ data: CheckoutResponse }>(
      `${base}/${feeId}/teams/${teamId}/checkout`,
      { method: 'POST', body: { approvalId, idempotencyKey } },
    )
    return res.data!
  }

  async function checkoutStatus(feeId: string, teamId: string, approvalId: string, idempotencyKey: string) {
    return api<{ data: { status: string } }>(`${base}/${feeId}/teams/${teamId}/checkout/status`, {
      method: 'POST', body: { approvalId, idempotencyKey },
    })
  }

  async function prepareApproval(feeId: string, teamId: string) {
    return api<{ data: { transactionId: string; tournamentName: string; feeTitle: string; teamName: string;
      organizerName: string; recipient: string; amount: number; currency: string } }>(
      `${base}/${feeId}/teams/${teamId}/checkout/approvals/prepare`, { method: 'POST' })
  }
  async function approvalStep<T>(feeId: string, teamId: string, step: string, body: Record<string, unknown>) {
    return api<{ data: T }>(`${base}/${feeId}/teams/${teamId}/checkout/approvals/${step}`, { method: 'POST', body })
  }

  return {
    listFees,
    createFee,
    deleteFee,
    checkout,
    checkoutStatus,
    prepareApproval,
    approvalStep,
  }
}
