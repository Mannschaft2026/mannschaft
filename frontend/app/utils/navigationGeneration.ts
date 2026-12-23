/**
 * 遷移の世代（CMP-260902-1016 AC-7。Codex4 P1-a / Codex6 P2-a）。
 *
 * Nuxt のルーターは各遷移の先頭（ミドルウェアより前）で `page:loading:start` を呼び、そのあとグローバルミドルウェアを
 * 順に実行し、named middleware を動的 import してから実行する。named middleware（`admin-scope-query`）が自分の
 * 実行時点で世代を読むと、import 待ちの間に始まった後発の遷移の世代を自分のものと取り違え、古い遷移の結果
 * （拒否トースト・誘導・503・反映）を破棄できない（Codex6 P2-a）。
 *
 * そこで世代は遷移の先頭で `to` ごとに刻む。刻むのはファイル名順で最初に動くグローバルミドルウェア
 * `00.admin-navigation-generation.global.ts`（静的 import。`page:loading:start` の直後に同期で動き、
 * 他のミドルウェアの await や動的 import に左右されない）。`to` は同じ遷移のミドルウェア・afterEach に同じ
 * オブジェクトで渡るので、WeakMap で紐付ける。
 */
import type { NuxtApp } from '#app'
import type { RouteLocationNormalized } from 'vue-router'

interface NavigationGenerationState {
  /** page:loading:start ごとに進む現在の世代。 */
  current: number
  /** 遷移（to）ごとの、その遷移が始まったときの世代。 */
  readonly byRoute: WeakMap<RouteLocationNormalized, number>
}

const states = new WeakMap<NuxtApp, NavigationGenerationState>()

function stateOf(nuxtApp: NuxtApp): NavigationGenerationState {
  let state = states.get(nuxtApp)
  if (!state) {
    const created: NavigationGenerationState = { current: 0, byRoute: new WeakMap() }
    nuxtApp.hook('page:loading:start', () => { created.current++ })
    states.set(nuxtApp, created)
    state = created
  }
  return state
}

/** 遷移の先頭で、この遷移（to）に現在の世代を刻む（先頭のグローバルミドルウェアから呼ぶ）。 */
export function stampNavigationGeneration(nuxtApp: NuxtApp, to: RouteLocationNormalized): void {
  const state = stateOf(nuxtApp)
  if (!state.byRoute.has(to)) state.byRoute.set(to, state.current)
}

/**
 * この遷移（to）の後に別の遷移が始まったかを返す関数を作る。
 * 刻印が無い（先頭のグローバルミドルウェアを経ない呼び出し）ときは、呼んだ時点の世代を刻む。
 */
export function navigationSupersededChecker(nuxtApp: NuxtApp, to: RouteLocationNormalized): () => boolean {
  const state = stateOf(nuxtApp)
  stampNavigationGeneration(nuxtApp, to)
  const started = state.byRoute.get(to)!
  return () => state.current !== started
}
