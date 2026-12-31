import { BLOG_AUTOSAVE_NOT_ALLOWED_CODE } from '~/utils/blogAutoSave'
import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

/** 応答のうち楽観ロックの version を含む部分（`data.audit.version`）。 */
type WithAuditVersion = { data?: { audit?: { version?: number | null } | null } | null } | null | undefined

/** public-visible・プレビュー用リンクの発行/無効化の応答（`data.version`）。 */
type WithDataVersion = { data?: { version?: number | null } | null } | null | undefined

export type BlogEditSaveResult = 'ok' | 'conflict' | 'error'

/**
 * 自動保存の結果。'suspended' は、公開中の記事への自動保存を BE が 409 CMS_030 で拒否したこと（CMP-261206-0729）。
 * 競合ではないので通知も conflict もせず、呼び出し元が自動保存だけを止める。
 */
export type BlogAutoSaveResult = BlogEditSaveResult | 'skipped' | 'suspended'

type Body = Record<string, unknown> | (() => Record<string, unknown>)

interface Deps {
  /** PUT 更新（個人用 / team・org 用のどちらでも可）。 */
  update: (postId: number, body: Record<string, unknown>) => Promise<WithAuditVersion>
  /** 下書き自動保存。 */
  autoSave: (postId: number, body: Record<string, unknown>) => Promise<WithAuditVersion>
  /** 競合（他の更新が間に入った）を検知したときの通知。入力中の内容は消さない。 */
  onConflict: () => void
}

function readAuditVersion(res: WithAuditVersion | WithDataVersion): number | undefined {
  const data = res?.data as { audit?: { version?: number | null } | null, version?: number | null } | null | undefined
  const next = data?.audit?.version ?? data?.version
  return typeof next === 'number' ? next : undefined
}

/**
 * ブログ編集画面の楽観ロック状態（CMP-261202-1739）。
 *
 * - BE の PUT・自動保存は request の version が必須で、保存済みの version と違えば 409（CMS_009）で何も書き換えない。
 *   読込・保存・自動保存の成功ごとに応答の audit.version で保持値を更新し、次の保存へその値を送る。
 * - 公開・セルフレビュー・公開表示の切替・プレビュー用リンクの発行/無効化も version を 1 進める（BE は照合しない）。
 *   その応答の version が「保持値 + 1」なら自分の操作の結果として採用し、「保持値と同じ」なら記事は変わっておらず
 *   他者の更新も無いのでそのまま続ける。それ以外なら間に他者の更新が入ったので競合として扱う
 *   （他者の更新を黙って取り込み、その本文を自動保存で上書きしないため）。
 * - 409・競合を検知したら自動保存と公開を止める。再読込は自動ではしない（入力中の内容を消さないため）。
 *   ただし自動保存への 409 CMS_030（公開中の記事は自動保存しない。CMP-261206-0729）は競合ではないので 'suspended' を返す。
 * - PUT・自動保存・PATCH は 1 本ずつ直列に送る（自分の操作どうしが重なって偽の 409 にならないように）。
 *   自動保存は通信中なら見送り、保存操作は直前の操作が終わるまで待つ（待機中の保存が既にあれば、それに合流する）。
 */
export function useBlogEditVersion(deps: Deps) {
  const version = ref<number | null>(null)
  const conflict = ref(false)
  const inflight = ref(0)
  /**
   * 直近の PUT・自動保存が 'error' になったときの HTTP ステータス（通信自体の失敗は undefined）。呼び出し元が利用者への
   * 通知を 4xx（入力内容）と 5xx（サーバー）で分けるために使う（CMP-261208-0559）。
   */
  const lastErrorStatus = ref<number | undefined>(undefined)
  /** 直近の PUT・自動保存の失敗の BE 業務エラーコード（CMS_035 など。無ければ undefined）。成功・エラー無しでは消す。 */
  const lastErrorCode = ref<string | undefined>(undefined)
  /** 送信中または待機中の操作があるか。 */
  const busy = computed(() => inflight.value > 0)
  /** 送信中と順番待ちの件数（離脱前の確認が、変更のない自動保存だけかを見分ける。CMP-261231-0025）。 */
  const pending = computed(() => inflight.value)

  let tail: Promise<unknown> = Promise.resolve()
  let queuedSave: Promise<BlogEditSaveResult> | null = null

  function exclusive<T>(fn: () => Promise<T>): Promise<T> {
    inflight.value++
    const run = tail.then(fn)
    tail = run.then(() => undefined, () => undefined)
    return run.finally(() => {
      inflight.value--
    })
  }

  function markConflict() {
    if (!conflict.value) deps.onConflict()
    conflict.value = true
  }

  /** 読込（getEditablePost）の応答の audit.version を保持値にする（無い応答では保持値を変えない）。 */
  function adopt(res: WithAuditVersion) {
    const next = readAuditVersion(res)
    if (next !== undefined) version.value = next
  }

  /** 競合状態を解く（最新の内容を読み込み直した後に呼ぶ）。 */
  function clearConflict() {
    conflict.value = false
  }

  function handleError(err: unknown): BlogEditSaveResult {
    const status = getLoadErrorHttpStatus(err)
    if (status === 409) {
      markConflict()
      return 'conflict'
    }
    lastErrorStatus.value = status
    lastErrorCode.value = getApiErrorCode(err)
    return 'error'
  }

  function resolveBody(body: Body): Record<string, unknown> {
    return typeof body === 'function' ? body() : body
  }

  /** PUT・自動保存の成功応答は、保持値 + 1 に更新される（BE は常に +1 する）。 */
  function adoptSaved(res: WithAuditVersion) {
    lastErrorCode.value = undefined
    adopt(res)
  }

  /**
   * PUT 更新。version を送り、成功したら応答の version に更新する。
   * 待機中の保存が既にあれば、それに合流する（Ctrl+S の連打で同じ保存を重ねて送らない）。
   */
  function save(postId: number, body: Body): Promise<BlogEditSaveResult> {
    if (version.value === null) {
      lastErrorStatus.value = undefined
      return Promise.resolve('error')
    }
    if (queuedSave) return queuedSave
    const queued: Promise<BlogEditSaveResult> = exclusive<BlogEditSaveResult>(async () => {
      queuedSave = null
      if (version.value === null) {
        lastErrorStatus.value = undefined
        return 'error'
      }
      try {
        adoptSaved(await deps.update(postId, { ...resolveBody(body), version: version.value }))
        return 'ok'
      } catch (err) {
        return handleError(err)
      }
    })
    queuedSave = queued
    return queued
  }

  /** 自動保存。競合中・他の通信中は送らない（見送る）。version を送り、成功したら応答の version に更新する。 */
  function runAutoSave(postId: number, body: Body): Promise<BlogAutoSaveResult> {
    if (conflict.value || version.value === null || busy.value) return Promise.resolve('skipped')
    return exclusive<BlogAutoSaveResult>(async () => {
      if (version.value === null) {
        lastErrorStatus.value = undefined
        return 'error'
      }
      try {
        adoptSaved(await deps.autoSave(postId, { ...resolveBody(body), version: version.value }))
        return 'ok'
      } catch (err) {
        if (getLoadErrorHttpStatus(err) === 409 && getApiErrorCode(err) === BLOG_AUTOSAVE_NOT_ALLOWED_CODE) {
          return 'suspended'
        }
        return handleError(err)
      }
    })
  }

  /**
   * PUT・自動保存以外の更新（公開・セルフレビュー・public-visible・却下・プレビュー用リンクなど）を直列に送る。
   * 応答の version が「保持値 + 1」なら採用し、「保持値と同じ」なら変更なしとして続ける。それ以外は競合として扱う
   * （通知して自動保存を止める）。
   * 通信自体の失敗は呼び出し元へそのまま投げる。
   */
  function patch<T extends WithAuditVersion | WithDataVersion>(send: () => Promise<T>): Promise<T> {
    return exclusive(async () => {
      const res = await send()
      if (version.value !== null) {
        const next = readAuditVersion(res)
        if (next === version.value + 1) version.value = next
        else if (next !== version.value) markConflict()
      }
      return res
    })
  }

  return { version, conflict, busy, pending, lastErrorStatus, lastErrorCode, adopt, clearConflict, save, runAutoSave, patch }
}
