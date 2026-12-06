/**
 * ブログ記事の複製（CMP-261206-2114）。編集画面・マイブログ・チーム/組織の一覧の 3 か所の入口で共有する。
 *
 * 確認ダイアログ（PrimeVue useConfirm）→ `POST /api/v1/blog/posts/{id}/duplicate` → 201 で新しい下書きの編集画面へ移る。
 * 書込の可否（作者・スコープの ADMIN/DEPUTY_ADMIN）は BE が判定する。入口側は編集できる人にだけボタンを出す。
 * 複製されるのは保存済みの内容（編集中の未保存分は含まれない）なので、確認文でそれを伝える。
 */
export function useBlogDuplicate() {
  const { t } = useI18n()
  const { duplicatePost } = useBlogApi()
  const { success, error: showError } = useNotification()
  const confirm = useConfirm()

  /** 複製中の記事 ID（ボタンの loading 表示用）。 */
  const duplicatingId = ref<number | null>(null)

  async function runDuplicate(postId: number): Promise<void> {
    duplicatingId.value = postId
    let newId: number
    try {
      const res = await duplicatePost(postId)
      newId = res.data.id
    } catch (err) {
      console.error('[blog] 記事の複製に失敗しました:', err)
      showError(t('blog.duplicate.failed'))
      return
    } finally {
      duplicatingId.value = null
    }
    success(t('blog.duplicate.success'))
    await navigateTo(`/blog/posts/${newId}/edit`)
  }

  function duplicate(postId: number): void {
    if (duplicatingId.value !== null) return
    confirm.require({
      message: t('blog.duplicate.confirm'),
      header: t('blog.duplicate.button'),
      icon: 'pi pi-copy',
      acceptLabel: t('blog.duplicate.button'),
      rejectLabel: t('button.cancel'),
      accept: () => runDuplicate(postId),
    })
  }

  return { duplicate, duplicatingId }
}
