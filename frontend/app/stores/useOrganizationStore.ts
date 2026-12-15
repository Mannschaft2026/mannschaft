import { defineStore } from 'pinia'

interface MyOrganization {
  id: number
  slug: string
  name: string
  nickname1: string | null
  iconUrl: string | null
  role: string
  orgType: string
  memberCount: number
}

export type FetchMyOrganizationsResult = { ok: true } | { ok: false; error: unknown }

// SSRの別リクエストや別Piniaへ、進行中の取得を共有しない。
const inFlightByStore = new WeakMap<object, Promise<FetchMyOrganizationsResult>>()

export const useOrganizationStore = defineStore('organization', {
  state: () => ({
    myOrganizations: [] as MyOrganization[],
    loading: false,
    fetchRequestId: 0,
  }),

  getters: {
    organizationCount: (state): number => state.myOrganizations.length,
    adminOrganizations: (state): MyOrganization[] =>
      state.myOrganizations.filter(o => o.role === 'ADMIN' || o.role === 'SYSTEM_ADMIN'),
  },

  actions: {
    /** 所属組織を取得する。失敗しても例外は投げず一覧を空にする（既存の呼び出し元の挙動）。 */
    async fetchMyOrganizations(): Promise<void> {
      await this.fetchMyOrganizationsWithResult()
    },

    /**
     * 所属組織を取得し、成否を返す。失敗を「所属なし」と区別したい呼び出し元はこちらを使う。
     * 進行中の取得は {@link fetchMyOrganizations} と共有する。
     */
    fetchMyOrganizationsWithResult(): Promise<FetchMyOrganizationsResult> {
      const inFlight = inFlightByStore.get(this)
      if (inFlight) return inFlight
      const requestId = ++this.fetchRequestId
      this.loading = true
      const request = (async (): Promise<FetchMyOrganizationsResult> => {
        try {
          const api = useApi()
          const response = await api<{ data: MyOrganization[] }>('/api/v1/me/organizations')
          if (requestId === this.fetchRequestId) this.myOrganizations = response.data
          return { ok: true }
        }
        catch (error) {
          if (requestId === this.fetchRequestId) this.myOrganizations = []
          return { ok: false, error }
        }
        finally {
          if (requestId === this.fetchRequestId) this.loading = false
        }
      })()
      inFlightByStore.set(this, request)
      void request.finally(() => {
        if (inFlightByStore.get(this) === request) inFlightByStore.delete(this)
      })
      return request
    },

    clear() {
      this.fetchRequestId++
      inFlightByStore.delete(this)
      this.myOrganizations = []
      this.loading = false
    },
  },
})
