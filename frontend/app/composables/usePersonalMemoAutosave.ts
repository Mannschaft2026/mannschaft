import { getApiErrorCode, getLoadErrorHttpStatus } from '~/utils/loadError'

export interface PersonalMemoTarget {
  scopeType: 'team' | 'organization'
  scopeId: string
  todoId: number
}

/** 1つの TODO の個人メモを開いてから離れるまでの状態。対象が替わったら作り直し、古い方は元の TODO 宛に保存を終える。 */
interface MemoSession extends PersonalMemoTarget {
  loading: boolean
  loadError: unknown
  text: string
  /** サーバーにある内容（未作成は空文字）。送信中と保存失敗後は、届いたか分からないので null。 */
  saved: string | null
  saving: boolean
  saveFailed: boolean
  justSaved: boolean
  /** 日本語などの変換中で、まだ text に入っていない未確定の文字が欄にあるか。 */
  composing: boolean
  running: Promise<void> | null
}

const AUTOSAVE_DELAY_MS = 1000
const SAVED_NOTICE_MS = 3000

/** 離脱時に送っている保存。すぐ開き直したときに、届く前の古い内容を読まないように待つ。 */
const leavingSaves = new Map<string, Promise<void>>()
const keyOf = (target: PersonalMemoTarget) => `${target.scopeType}:${target.scopeId}:${target.todoId}`

/** 個人メモが未作成（404 TODO_060）か。他の 404 は取得・保存の失敗として扱う。 */
const isMemoMissing = (error: unknown) => getLoadErrorHttpStatus(error) === 404 && getApiErrorCode(error) === 'TODO_060'

/** 空白だけのメモは BE が受け付けない（@NotBlank）ので、メモ無しとして扱う。 */
const contentOf = (session: MemoSession) => (session.text.trim() === '' ? '' : session.text)
const isDirty = (session: MemoSession) => session.saved !== contentOf(session)

/**
 * TODO の個人メモの取得と自動保存。
 *
 * 保存は1本ずつ送り、送信中の追加入力は続けて送る。離脱（unmount・対象の切替）と、KeepAlive で隠れるときは
 * 未保存分を元の TODO 宛に送る。隠れている間も本文と失敗の状態を保ち、戻ると再試行できる。
 * 再読込・タブ閉じでは未保存（保存失敗中・変換中の未確定文字を含む）のときだけブラウザの警告を出す。
 */
export function usePersonalMemoAutosave(getTarget: () => PersonalMemoTarget) {
  const memoApi = useTodoMemo()
  const notification = useNotification()
  const errorReport = useErrorReport()
  const { t } = useI18n()

  const createSession = (): MemoSession => reactive({
    ...getTarget(),
    loading: true,
    loadError: null,
    text: '',
    saved: '',
    saving: false,
    saveFailed: false,
    justSaved: false,
    composing: false,
    running: null,
  })
  const session = shallowRef(createSession())

  let phase: 'visible' | 'hidden' | 'left' = 'visible'
  let autosaveTimer: ReturnType<typeof setTimeout> | undefined
  let noticeTimer: ReturnType<typeof setTimeout> | undefined

  async function load(target: MemoSession) {
    target.loading = true
    target.loadError = null
    try {
      await leavingSaves.get(keyOf(target))
      const res = await memoApi.getPersonalMemo(target.scopeType, target.scopeId, target.todoId)
      target.text = target.saved = res.data.memo
    } catch (error) {
      if (!isMemoMissing(error)) {
        target.loadError = error
        errorReport.captureQuiet(error, { context: 'todo.personalMemo.load' })
      }
    } finally {
      target.loading = false
    }
  }

  async function send(target: MemoSession, content: string) {
    if (content !== '') {
      await memoApi.upsertPersonalMemo(target.scopeType, target.scopeId, target.todoId, { memo: content })
      return
    }
    try {
      await memoApi.deletePersonalMemo(target.scopeType, target.scopeId, target.todoId)
    } catch (error) {
      // 既に無ければ、消した状態と同じ
      if (!isMemoMissing(error)) throw error
    }
  }

  async function sendUntilClean(target: MemoSession) {
    clearTimeout(noticeTimer)
    target.justSaved = false
    target.saveFailed = false
    target.saving = true
    try {
      while (isDirty(target)) {
        const content = contentOf(target)
        target.saved = null
        await send(target, content)
        target.saved = content
      }
      // 未確定の文字が残る間は、欄の内容がすべて保存されたわけではない
      if (target.composing) return
      target.justSaved = true
      noticeTimer = setTimeout(() => { target.justSaved = false }, SAVED_NOTICE_MS)
    } catch (error) {
      target.saveFailed = true
      errorReport.captureQuiet(error, { context: 'todo.personalMemo.save' })
    } finally {
      target.saving = false
      target.running = null
    }
  }

  function save(target: MemoSession): Promise<void> {
    // 送るものが無ければ、保存したとも表示しない
    if (!target.running && !isDirty(target)) return Promise.resolve()
    // 送信中なら、その処理が追加入力まで続けて送る
    if (!target.running) target.running = sendUntilClean(target)
    return target.running
  }

  async function saveBeforeLeave(target: MemoSession) {
    await target.running
    if (isDirty(target)) await save(target)
    // 送っている間に戻って見えているなら、欄のそばの失敗表示で分かる
    if (!isDirty(target) || (target === session.value && phase === 'visible')) return
    const kept = target === session.value && phase === 'hidden'
    notification.error(t(kept ? 'todo_page.memo.hidden_save_failed' : 'todo_page.memo.leave_save_failed'))
  }

  function leave(target: MemoSession): Promise<void> {
    clearTimeout(autosaveTimer)
    if (!isDirty(target)) return Promise.resolve()
    const key = keyOf(target)
    const task = saveBeforeLeave(target).finally(() => {
      if (leavingSaves.get(key) === task) leavingSaves.delete(key)
    })
    leavingSaves.set(key, task)
    return task
  }

  function onInput(event: Event) {
    const target = session.value
    target.justSaved = false
    // 変換中は v-model が値を更新しない。確定（取り消し）すると、v-model が isComposing の無い input を発火し直す。
    // 変換を始める前に確定していた分のタイマーは、そのまま動かして保存する
    target.composing = event instanceof InputEvent && event.isComposing
    if (target.composing) return
    clearTimeout(autosaveTimer)
    autosaveTimer = setTimeout(() => { void save(target) }, AUTOSAVE_DELAY_MS)
  }

  function retrySave() {
    clearTimeout(autosaveTimer)
    return save(session.value)
  }

  function onBeforeUnload(event: BeforeUnloadEvent) {
    if (session.value.composing || isDirty(session.value) || leavingSaves.size > 0) event.preventDefault()
  }

  onMounted(() => {
    window.addEventListener('beforeunload', onBeforeUnload)
    void load(session.value)
  })
  watch(() => keyOf(getTarget()), () => {
    void leave(session.value)
    session.value = createSession()
    void load(session.value)
  })
  onActivated(() => { phase = 'visible' })
  onDeactivated(() => {
    if (phase === 'left') return
    phase = 'hidden'
    void leave(session.value)
  })
  onBeforeUnmount(() => {
    phase = 'left'
    // 離脱時の保存を送り終えるまでは、タブ閉じの警告を残す
    void leave(session.value).finally(() => window.removeEventListener('beforeunload', onBeforeUnload))
  })

  return { session, onInput, retrySave, reload: () => load(session.value) }
}
