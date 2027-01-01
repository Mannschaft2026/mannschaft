import type { InjectionKey } from 'vue'

/**
 * 個別ページの枠（layouts/team.vue・organization.vue）が、メニューの出し分けに使う権限の取り直しを配下へ渡す口。
 * 枠の中でロールが変わる操作（ScopeDeniedEntry でサポーターになる）をした部品が呼び、再読み込みなしでメニューを出す
 * （CMP-261226-0029 A-13）。枠が無い場所（親シェルのルートなど）では提供されない。
 */
export const SCOPE_FRAME_ROLE_RELOAD: InjectionKey<() => Promise<unknown>> = Symbol('scopeFrameRoleReload')
