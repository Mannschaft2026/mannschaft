/**
 * ブログ編集画面の公開範囲の「未保存の変更」の管理（CMP-261008-1704）。
 *
 * - 画面で変えた（または匿名の FOLLOWERS_ONLY を PRIVATE に倒した）ときだけ保存で送る。未送信は BE が「変更なし」と解釈する。
 * - 保存中に値が変わっても取りこぼさない: 保存開始時点の版（revision）を覚え、成功時に版が変わっていなければ dirty を解除する。
 */
export function useBlogVisibilityDraft() {
  const visibility = ref('PRIVATE')
  const identity = ref<string | null>(null)
  const isPersonal = ref(true)
  const dirty = ref(false)
  const downgraded = ref(false)
  let revision = 0

  function load(ctx: { isPersonal: boolean, identity: string | null, visibility: string }) {
    const normalized = normalizeLoadedBlogVisibility(ctx)
    isPersonal.value = ctx.isPersonal
    identity.value = ctx.identity
    visibility.value = normalized.visibility
    downgraded.value = normalized.downgraded
    dirty.value = normalized.downgraded
    revision++
  }

  function change(value: string) {
    visibility.value = value
    dirty.value = true
    downgraded.value = false
    revision++
  }

  /** 保存の送信ボディ（個人記事で未保存の変更があるときだけ visibility を含む）と、開始時点の版。 */
  function beginSave(): { body: { visibility?: string }, revision: number } {
    return {
      body: dirty.value && isPersonal.value ? { visibility: visibility.value } : {},
      revision,
    }
  }

  /** 保存の成功を反映する。保存中に変更されていれば dirty を残す。 */
  function commit(save: { revision: number }) {
    if (save.revision !== revision) return
    dirty.value = false
    downgraded.value = false
  }

  return { visibility, identity, isPersonal, dirty, downgraded, load, change, beginSave, commit }
}
