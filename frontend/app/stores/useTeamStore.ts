import { defineStore } from 'pinia'

interface MyTeam {
  id: number
  slug: string
  name: string
  nickname1: string | null
  iconUrl: string | null
  role: string
  template: string
  memberCount: number
}

export interface FetchMyTeamsOptions {
  signal?: AbortSignal
}

export type FetchMyTeamsResult = { ok: true } | { ok: false; error: unknown }

// SSRの別リクエストや別Piniaへ進行中の取得を共有しない。
const inFlightByStore = new WeakMap<object, { requestId: number, promise: Promise<FetchMyTeamsResult> }>()

export const useTeamStore = defineStore('team', {
  state: () => ({
    myTeams: [] as MyTeam[],
    loading: false,
    fetchRequestId: 0,
  }),

  getters: {
    teamCount: (state): number => state.myTeams.length,
    adminTeams: (state): MyTeam[] =>
      state.myTeams.filter(t => t.role === 'ADMIN' || t.role === 'SYSTEM_ADMIN'),
  },

  actions: {
    async fetchMyTeams(options: FetchMyTeamsOptions = {}): Promise<void> {
      if (options.signal) {
        await this.fetchMyTeamsWithResult(options)
        return
      }
      await this.fetchMyTeamsShared()
    },

    /**
     * 進行中の取得（signal なし）を共有して所属チームを取得し、成否を返す。
     * {@link fetchMyTeams} と同じ共有規則で、失敗を「所属なし」と区別したい呼び出し元が使う。
     */
    fetchMyTeamsShared(): Promise<FetchMyTeamsResult> {
      const inFlight = inFlightByStore.get(this)
      if (inFlight?.requestId === this.fetchRequestId) return inFlight.promise
      const request = this.fetchMyTeamsWithResult()
      inFlightByStore.set(this, { requestId: this.fetchRequestId, promise: request })
      void request.finally(() => {
        if (inFlightByStore.get(this)?.promise === request) inFlightByStore.delete(this)
      })
      return request
    },

    async fetchMyTeamsWithResult(
      options: FetchMyTeamsOptions = {},
    ): Promise<FetchMyTeamsResult> {
      const requestId = ++this.fetchRequestId
      this.loading = true
      try {
        const api = useApi()
        const response = await api<{ data: MyTeam[] }>('/api/v1/me/teams', {
          signal: options.signal,
        })
        if (requestId === this.fetchRequestId) this.myTeams = response.data
        return { ok: true }
      } catch (error) {
        if (requestId === this.fetchRequestId) this.myTeams = []
        return { ok: false, error }
      } finally {
        if (requestId === this.fetchRequestId) this.loading = false
      }
    },

    clear() {
      this.fetchRequestId++
      inFlightByStore.delete(this)
      this.myTeams = []
      this.loading = false
    },
  },
})
