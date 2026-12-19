import type {
  MyTournamentFeesResponse,
  TournamentFeeCheckoutRequest,
  TournamentFeeCheckoutResponse,
} from '~/types/tournament'

export function useTournamentFeeApi() {
  const api = useApi()

  async function getMyTournamentFees(): Promise<{ data: MyTournamentFeesResponse }> {
    return api<{ data: MyTournamentFeesResponse }>('/api/v1/tournament-fees/my')
  }

  async function checkoutFee(
    feeId: string,
    req?: TournamentFeeCheckoutRequest,
  ): Promise<{ data: TournamentFeeCheckoutResponse }> {
    return api<{ data: TournamentFeeCheckoutResponse }>(
      `/api/v1/tournament-fees/${feeId}/checkout`,
      { method: 'POST', body: req ?? {} },
    )
  }

  async function prepareApproval(feeId: string) {
    return api<{ data: { payment: { transactionId: string; itemId: number; itemName: string;
      beneficiaryUserId: number; beneficiaryName: string; recipient: string; faceAmount: number;
      payerFee: number; amount: number; currency: string }; tournamentName: string; feeTitle: string } }>(
      `/api/v1/tournament-fees/${feeId}/checkout/approvals/prepare`, { method: 'POST' })
  }
  async function approvalStep<T>(feeId: string, step: string, body: Record<string, unknown>) {
    return api<{ data: T }>(`/api/v1/tournament-fees/${feeId}/checkout/approvals/${step}`, { method: 'POST', body })
  }
  return { getMyTournamentFees, checkoutFee, prepareApproval, approvalStep }
}
