import type { ProjectDetailResponse, ProjectDetailView, UpdateProjectRequest } from '~/types/project'

/**
 * プロジェクト画面の表示値ヘルパ（CMP-261105-1507）。
 */

/**
 * 進捗率（BE は 0〜100 の百分率で返す）を表示用の整数％にする。
 * 以前は FE が更に 100 倍して 5000% などと出していたため、百分率はそのまま丸めるだけにする。
 */
export function toProgressPercent(rate: number | null | undefined): number {
  const n = Number(rate)
  if (!Number.isFinite(n)) return 0
  return Math.min(100, Math.max(0, Math.round(n)))
}

/**
 * マイルストーンの完了数と総数。
 * - 詳細 API: 配列（各要素の `completed`）から数える
 * - 一覧 API: 集計形 `{ total, completed }` をそのまま読む
 */
export function countMilestones(
  milestones: { completed: boolean }[] | { total: number; completed: number } | null | undefined,
): { total: number; completed: number } {
  if (!milestones) return { total: 0, completed: 0 }
  if (Array.isArray(milestones)) {
    return { total: milestones.length, completed: milestones.filter((m) => m.completed).length }
  }
  return { total: milestones.total ?? 0, completed: milestones.completed ?? 0 }
}

/**
 * ネスト形のプロジェクト詳細レスポンスを、画面が読むフラット形（ProjectDetailView）に直す。
 * progressRate は BE の百分率のまま保持する（表示時に toProgressPercent で丸める）。
 */
export function normalizeProjectDetail(detail: ProjectDetailResponse): ProjectDetailView {
  return {
    id: detail.id,
    title: detail.content.title,
    description: detail.content.description,
    emoji: detail.content.emoji,
    color: detail.content.color,
    dueDate: detail.schedule.dueDate,
    daysRemaining: detail.schedule.daysRemaining,
    status: detail.meta.status,
    progressRate: detail.progress.progressRate,
    totalTodos: detail.progress.totalTodos,
    completedTodos: detail.progress.completedTodos,
    milestones: countMilestones(detail.milestones),
    createdBy: detail.audit.createdBy,
    createdAt: '',
  }
}

/**
 * 編集欄の初期値。更新 API（PUT）はここに挙げた項目を全て置き換えるので、今の値を漏れなく入れる（CMP-261231-1514）。
 * 未設定の項目は undefined（送らない）にする。BE では未設定のまま残り、空文字や既定の色に変わらない。
 * 公開範囲と状態は編集欄に無い。送らなければ BE が今の値を保つので、含めない。
 */
export function toProjectEditForm(project: ProjectDetailView): UpdateProjectRequest {
  return {
    title: project.title,
    description: project.description ?? undefined,
    emoji: project.emoji ?? undefined,
    color: project.color ?? undefined,
    dueDate: project.dueDate ?? undefined,
  }
}

/**
 * 保存できた内容を、画面が持つプロジェクトへ反映する。
 * 直後の読み直しに失敗しても、次の編集が古い値から始まって保存済みの値を巻き戻さないようにする。
 */
export function applyProjectEdit(project: ProjectDetailView, saved: UpdateProjectRequest): ProjectDetailView {
  const dueDate = saved.dueDate || null
  return {
    ...project,
    title: saved.title ?? project.title,
    description: saved.description ?? null,
    emoji: saved.emoji ?? null,
    color: saved.color ?? null,
    dueDate,
    // 残り日数は BE が計算する。期限が変わったら、読み直すまで不明とする
    daysRemaining: dueDate === project.dueDate ? project.daysRemaining : null,
  }
}
