import type {
  CommitteeListItem,
  CommitteeDetail,
  CommitteeDetailView,
  CommitteeMember,
  CommitteeDistributionLog,
  CommitteeDistributeRequest,
} from '~/types/committee'
import type { SpringPage } from '~/types/api'
import { toPagedResponse } from '~/utils/toPagedResponse'

export type CommitteeStatusAction = 'ACTIVATE' | 'CLOSE' | 'ARCHIVE' | 'REOPEN'

export type CommitteeListResponse = { data: SpringPage<CommitteeListItem> }
export type CommitteeDistributionsResponse = { data: SpringPage<CommitteeDistributionLog> }

export function useCommitteeApi() {
  const api = useApi()

  async function listCommittees(orgId: string, params?: { page?: number; size?: number }) {
    const query = new URLSearchParams({ page: String(params?.page ?? 0), size: String(params?.size ?? 20) })
    const res = await api<CommitteeListResponse>(`/api/v1/organizations/${orgId}/committees?${query}`)
    return toPagedResponse(res.data)
  }

  async function createCommittee(orgId: string, body: Record<string, unknown>) {
    return api<{ data: CommitteeDetail }>(`/api/v1/organizations/${orgId}/committees`, {
      method: 'POST',
      body,
    })
  }

  async function getCommittee(committeeId: number) {
    return api<{ data: CommitteeDetailView }>(`/api/v1/committees/${committeeId}`)
  }

  async function updateCommittee(committeeId: number, body: Record<string, unknown>) {
    return api<{ data: CommitteeDetail }>(`/api/v1/committees/${committeeId}`, {
      method: 'PATCH',
      body,
    })
  }

  async function transitionStatus(committeeId: number, action: CommitteeStatusAction) {
    return api<{ data: CommitteeDetail }>(`/api/v1/committees/${committeeId}/status`, {
      method: 'POST',
      body: { action },
    })
  }

  async function listMembers(committeeId: number) {
    return api<{ data: CommitteeMember[] }>(`/api/v1/committees/${committeeId}/members`)
  }

  async function removeMember(committeeId: number, userId: number) {
    return api(`/api/v1/committees/${committeeId}/members/${userId}`, { method: 'DELETE' })
  }

  async function leaveCommittee(committeeId: number) {
    return api(`/api/v1/committees/${committeeId}/leave`, { method: 'POST' })
  }

  async function listDistributions(committeeId: number, params?: { page?: number; size?: number }) {
    const query = new URLSearchParams({ page: String(params?.page ?? 0), size: String(params?.size ?? 20) })
    const res = await api<CommitteeDistributionsResponse>(
      `/api/v1/committees/${committeeId}/distributions?${query}`,
    )
    return toPagedResponse(res.data)
  }

  async function distribute(committeeId: number, body: CommitteeDistributeRequest) {
    return api<{ data: CommitteeDistributionLog }>(`/api/v1/committees/${committeeId}/distributions`, {
      method: 'POST',
      body,
    })
  }

  return {
    listCommittees,
    createCommittee,
    getCommittee,
    updateCommittee,
    transitionStatus,
    listMembers,
    removeMember,
    leaveCommittee,
    listDistributions,
    distribute,
  }
}
