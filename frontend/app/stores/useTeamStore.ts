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
    /**
     * 最新の取得（後から始めた取得が優先）の失敗。成功・clear で null に戻る。どの経路（fetchMyTeams・
     * fetchMyTeamsShared・fetchMyTeamsWithResult）の取得でも更新し、失敗で一覧が空になった理由を
     * 一覧の利用者（管理メニュー等）が共有できるようにする（CMP-260902-1016 AC-10 Codex7 P2-a）。
     */
    lastFetchError: null as unknown,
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
        if (requestId === this.fetchRequestId) {
          this.myTeams = response.data
          this.lastFetchError = null
        }
        return { ok: true }
      } catch (error) {
        if (requestId === this.fetchRequestId) {
          this.myTeams = []
          this.lastFetchError = error
        }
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
      this.lastFetchError = null
    },
  },
})
