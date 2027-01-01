import type { KbPageSummaryResponse } from '~/types/knowledgeBase'

export interface KbTreeNode {
  page: KbPageSummaryResponse
  /** 画面上の階層。親が見えないページは最上位（0）になる。 */
  level: number
  children: KbTreeNode[]
}

/**
 * 平らなページ一覧を階層に組み立てる。兄弟の並びは入力の順。
 * 親が一覧に含まれない（閲覧できない）ページは、消さずに最上位へ出す（CMP-261227-1423 AC-19）。
 */
export function buildKbTree(pages: KbPageSummaryResponse[]): KbTreeNode[] {
  const ids = new Set(pages.map(page => page.id))
  const byParent = new Map<number | null, KbPageSummaryResponse[]>()
  for (const page of pages) {
    const key = page.parentId !== null && ids.has(page.parentId) ? page.parentId : null
    const siblings = byParent.get(key)
    if (siblings) siblings.push(page)
    else byParent.set(key, [page])
  }

  function build(parentId: number | null, level: number): KbTreeNode[] {
    return (byParent.get(parentId) ?? []).map(page => ({
      page,
      level,
      children: build(page.id, level + 1),
    }))
  }

  return build(null, 0)
}

/** 階層を、画面の上から順の一列にする。 */
export function flattenKbTree(nodes: KbTreeNode[]): KbTreeNode[] {
  return nodes.flatMap(node => [node, ...flattenKbTree(node.children)])
}
