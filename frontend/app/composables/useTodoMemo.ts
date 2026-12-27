import { buildApiScopeBase as buildBase } from '~/utils/apiScope'
import type {
  SharedMemoListResponse,
  PersonalMemo,
  SharedMemoEntry,
  CreateSharedMemoRequest,
  UpdateSharedMemoRequest,
  UpsertPersonalMemoRequest,
} from '~/types/todo'

export function useTodoMemo() {
  const api = useApi()

  // === 共有メモ ===

  /**
   * 共有メモ一覧を取得する（ページネーション20件）
   * GET /api/v1/teams/{teamId}/todos/{todoId}/memos
   */
  async function getSharedMemos(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
    page: number = 0,
  ): Promise<SharedMemoListResponse> {
    return api<SharedMemoListResponse>(
      `${buildBase(scopeType, scopeId)}/todos/${todoId}/memos?page=${page}&size=20`,
    )
  }

  /**
   * 共有メモを作成する（引用返信にも対応）
   * POST /api/v1/teams/{teamId}/todos/{todoId}/memos
   */
  async function createSharedMemo(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
    body: CreateSharedMemoRequest,
  ) {
    return api<{ data: SharedMemoEntry }>(`${buildBase(scopeType, scopeId)}/todos/${todoId}/memos`, {
      method: 'POST',
      body,
    })
  }

  /**
   * 共有メモを更新する（本人のみ）
   * PUT /api/v1/teams/{teamId}/todos/{todoId}/memos/{memoId}
   */
  async function updateSharedMemo(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
    memoId: number,
    body: UpdateSharedMemoRequest,
  ) {
    return api(
      `${buildBase(scopeType, scopeId)}/todos/${todoId}/memos/${memoId}`,
      { method: 'PUT', body },
    )
  }

  /**
   * 共有メモを削除する（本人 or ADMIN）
   * DELETE /api/v1/teams/{teamId}/todos/{todoId}/memos/{memoId}
   */
  async function deleteSharedMemo(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
    memoId: number,
  ) {
    return api(
      `${buildBase(scopeType, scopeId)}/todos/${todoId}/memos/${memoId}`,
      { method: 'DELETE' },
    )
  }

  // === 個人メモ ===

  /**
   * 個人メモを取得する（自分のみ閲覧可能）。未作成のときは 404 TODO_060 になる
   * GET /api/v1/teams/{teamId}/todos/{todoId}/my-memo
   */
  async function getPersonalMemo(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
  ): Promise<{ data: PersonalMemo }> {
    return api<{ data: PersonalMemo }>(
      `${buildBase(scopeType, scopeId)}/todos/${todoId}/my-memo`,
    )
  }

  /**
   * 個人メモを保存する（UPSERT）。空白だけの本文は 400 になるので、消すときは deletePersonalMemo を使う
   * PUT /api/v1/teams/{teamId}/todos/{todoId}/my-memo
   */
  async function upsertPersonalMemo(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
    body: UpsertPersonalMemoRequest,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/todos/${todoId}/my-memo`, {
      method: 'PUT',
      body,
    })
  }

  /**
   * 個人メモを削除する。未作成のときは 404 TODO_060 になる
   * DELETE /api/v1/teams/{teamId}/todos/{todoId}/my-memo
   */
  async function deletePersonalMemo(
    scopeType: 'team' | 'organization',
    scopeId: string,
    todoId: number,
  ) {
    return api(`${buildBase(scopeType, scopeId)}/todos/${todoId}/my-memo`, { method: 'DELETE' })
  }

  return {
    getSharedMemos,
    createSharedMemo,
    updateSharedMemo,
    deleteSharedMemo,
    getPersonalMemo,
    upsertPersonalMemo,
    deletePersonalMemo,
  }
}
