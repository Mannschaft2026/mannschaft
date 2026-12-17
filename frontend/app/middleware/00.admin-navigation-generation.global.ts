/**
 * 遷移の世代を遷移の先頭で to ごとに刻む（CMP-260902-1016 AC-7。Codex6 P2-a）。
 * ファイル名の `00.admin` でグローバルミドルウェアの最初に動かす（`page:loading:start` の直後。他のミドルウェアの
 * await や named middleware の動的 import より前）。仕組みは `utils/navigationGeneration.ts`。
 */
import { stampNavigationGeneration } from '~/utils/navigationGeneration'

export default defineNuxtRouteMiddleware((to) => {
  if (import.meta.server) return
  stampNavigationGeneration(useNuxtApp(), to)
})
