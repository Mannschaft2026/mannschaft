/**
 * チーム・組織の TODO を見られる・作れるロールか。サポーター・ゲストは見ることも含めて対象外
 * （BE の TodoAccessPolicy と同じ。docs/security/todo_access_policy_design.md §2.1）。
 * 選択肢・宛先の候補を絞るときに使う。
 */
export function canAccessScopeTodos(role: string | null | undefined): boolean {
  return role !== 'SUPPORTER' && role !== 'GUEST'
}

/**
 * チーム・組織の TODO の内容（題名・期限・優先度・進捗の計算方法）を直せる人か。管理者・副管理者・作成者・担当者だけ
 * （BE の TodoAccessPolicy の「内容を直す」と同じ）。
 */
export function canEditTodoContent(
  todo: { audit?: { createdBy?: { id: number } }; assignees: { userId: number }[] } | null,
  userId: number | undefined,
  isAdminOrDeputy: boolean,
): boolean {
  if (isAdminOrDeputy) return true
  if (!todo || userId === undefined) return false
  return todo.audit?.createdBy?.id === userId || todo.assignees.some((a) => a.userId === userId)
}
