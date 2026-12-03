import { getLoadErrorHttpStatus } from '~/utils/loadError'

/** 応答のうち楽観ロックの version を含む部分（`data.audit.version`）。 */
type WithAuditVersion = { data?: { audit?: { version?: number | null } | null } | null } | null | undefined

export type BlogEditSaveResult = 'ok' | 'conflict' | 'error'

interface Deps {
  /** PUT 更新（個人用 / team・org 用のどちらでも可）。 */
  update: (postId: number, body: Record<string, unknown>) => Promise<WithAuditVersion>
  /** 下書き自動保存。 */
  autoSave: (postId: number, body: Record<string, unknown>) => Promise<WithAuditVersion>
  /** 競合（409）を受けたときの通知。入力中の内容は消さない。 */
  onConflict: () => void
}

/**
 * ブログ編集画面の楽観ロック状態（CMP-261202-1739）。
 *
 * BE の PUT・自動保存は request の version が必須で、保存済みの version と違えば 409（CMS_009）で何も書き換えない。
 * 読込・保存・自動保存の成功ごとに応答の audit.version で保持値を更新し、次の保存へその値を送る。
 * 409 を受けたら競合状態にして自動保存を止める。再読込は自動ではしない（入力中の内容を消さないため）。
 */
export function useBlogEditVersion(deps: Deps) {
  const version = ref<number | null>(null)
  const conflict = ref(false)

  /** 応答の audit.version を取り込む（無い応答では保持値を変えない）。 */
  function adopt(res: WithAuditVersion) {
    const next = res?.data?.audit?.version
    if (typeof next === 'number') version.value = next
  }

  /** 競合状態を解く（最新の内容を読み込み直した後に呼ぶ）。 */
  function clearConflict() {
    conflict.value = false
  }

  function handleError(err: unknown): BlogEditSaveResult {
    if (getLoadErrorHttpStatus(err) === 409) {
      if (!conflict.value) deps.onConflict()
      conflict.value = true
      return 'conflict'
    }
    return 'error'
  }

  /** PUT 更新。version を送り、成功したら応答の version に更新する。 */
  async function save(postId: number, body: Record<string, unknown>): Promise<BlogEditSaveResult> {
    if (version.value === null) return 'error'
    try {
      adopt(await deps.update(postId, { ...body, version: version.value }))
      return 'ok'
    } catch (err) {
      return handleError(err)
    }
  }

  /** 自動保存。競合中は送らない。version を送り、成功したら応答の version に更新する。 */
  async function runAutoSave(postId: number, body: Record<string, unknown>): Promise<BlogEditSaveResult | 'skipped'> {
    if (conflict.value || version.value === null) return 'skipped'
    try {
      adopt(await deps.autoSave(postId, { ...body, version: version.value }))
      return 'ok'
    } catch (err) {
      return handleError(err)
    }
  }

  return { version, conflict, adopt, clearConflict, save, runAutoSave }
}
