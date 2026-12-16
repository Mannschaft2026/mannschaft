/**
 * ブログ記事の自動保存を止める状態（CMP-261206-0729）。
 *
 * 公開側に出る状態（PUBLISHED は公開一覧・詳細、ARCHIVED は URL の直打ち）の記事では、自動保存が公開中の内容を
 * その場で書き換えてしまうため送らない。BE も同じ集合を 409 CMS_030 で拒否する
 * （`BlogPostService.AUTO_SAVE_REJECTED_STATUSES`。両者は仕様 F06.1 で同じ集合と定める）。
 */
export const BLOG_AUTOSAVE_SUSPENDED_STATUSES: readonly string[] = ['PUBLISHED', 'ARCHIVED']

/** 公開中の記事への自動保存を BE が拒否したときのエラーコード。競合（CMS_009）とは扱いを分ける。 */
export const BLOG_AUTOSAVE_NOT_ALLOWED_CODE = 'CMS_030'

/** その状態の記事で自動保存を止めるか。 */
export function isBlogAutoSaveSuspendedStatus(status: string | null | undefined): boolean {
  return typeof status === 'string' && BLOG_AUTOSAVE_SUSPENDED_STATUSES.includes(status)
}
