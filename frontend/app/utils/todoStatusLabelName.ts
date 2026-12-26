import { SYSTEM_LABEL_ID, type TodoStatusLabelInfo } from '~/types/todoStatusLabel'

/** ステータスラベルの表示名。DB に日本語で入っているシステム既定の3件だけ辞書の訳にし、利用者が作ったラベルは名前のまま返す。 */
export function todoStatusLabelName(label: Pick<TodoStatusLabelInfo, 'id' | 'name'> | null | undefined, t: (key: string) => string): string {
  const bucket = Object.entries(SYSTEM_LABEL_ID).find(([, id]) => id === label?.id)?.[0]
  return bucket ? t(`todo.statusLabel.bucket.${bucket}`) : label?.name ?? ''
}
