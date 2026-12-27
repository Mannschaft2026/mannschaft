import { buildApiScopeBase as buildBase } from '~/utils/apiScope'
export function useExportApi() {
  const api = useApi()

  async function startExport(
    scopeType: 'team' | 'organization',
    scopeId: string,
    body: { targets: string[]; format: 'CSV' | 'JSON' },
  ) {
    const base = buildBase(scopeType, scopeId)
    const res = await api<{ data: { jobId: string } }>(`${base}/export`, {
      method: 'POST',
      body,
    })
    return res.data
  }

  async function getStatus(jobId: string) {
    const res = await api<{ data: { jobId: string; status: 'PENDING' | 'PROCESSING' | 'COMPLETED' | 'FAILED'; progress: number; downloadUrl: string | null } }>(
      `/api/v1/export/status/${jobId}`,
    )
    return res.data
  }

  async function download(jobId: string) {
    const res = await api<{ data: { url: string } }>(`/api/v1/export/download/${jobId}`)
    return res.data
  }

  return { startExport, getStatus, download }
}
