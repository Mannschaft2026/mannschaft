import {
  BUCKET_DEFAULT_COLOR,
  SYSTEM_LABEL_ID,
  type TodoStatusLabelBucket,
  type TodoStatusLabelInfo,
} from '~/types/todoStatusLabel'

/** Wave 1 DTO刷新: MyTodo はネスト構造の TodoResponse を反映 */
export interface MyTodo {
  id: number
  /** @deprecated 旧フラットフィールド互換 — scope?.scopeType を優先使用 */
  scopeType: string
  /** @deprecated 旧フラットフィールド互換 — scope?.scopeId を優先使用 */
  scopeId: string | null
  /** TEAM / ORGANIZATION の slug（URL遷移用）。PERSONAL は null。 */
  scopeSlug: string | null
  scope?: {
    scopeType?: string
    scopeId?: string | null
    projectId?: number | null
    milestoneId?: number | null
    /** TEAM / ORGANIZATION の slug（URL遷移用）。PERSONAL は null。 */
    scopeSlug?: string | null
  }
  content?: {
    title?: string
    description?: string | null
    startDate?: string | null
    progressRate?: number | null
    progressManual?: boolean
    sortOrder?: number
  }
  schedule?: {
    dueDate?: string | null
    dueTime?: string | null
    daysRemaining?: number | null
    linkedScheduleId?: number | null
  }
  /** @deprecated 旧フラットフィールド互換 — ステータスバケット */
  status: string
  /** F02.3.1 — カスタムステータスラベル（NULL の場合は SYSTEM 既定にフォールバック） — @deprecated 旧フラットフィールド互換 */
  statusLabel: TodoStatusLabelInfo | null
  /** @deprecated 旧フラットフィールド互換 */
  priority: string
  /** @deprecated 旧フラットフィールド互換 — schedule?.dueDate を優先使用 */
  dueDate: string | null
  /** @deprecated 旧フラットフィールド互換 — schedule?.daysRemaining を優先使用 */
  daysRemaining: number | null
  /** @deprecated 旧フラットフィールド互換 — content?.startDate を優先使用 */
  startDate: string | null
  assignees: Array<{ id: number; userId: number; displayName: string; avatarUrl: string | null }>
  createdAt: string
}

export interface ListGroup {
  key: string
  label: string
  icon: string
  color: string
  /** ヘッダー帯の背景色（看板ビューの列ヘッダーと揃える） */
  headerBg: string
  todos: MyTodo[]
}

export interface KanbanCol {
  status: string
  label: string
  color: string
  headerColor: string
  todos: MyTodo[]
}

/** ステータス変更の要求。statusLabel は選んだラベルの表示用で、API には送らない。 */
export interface TodoStatusChange {
  status?: string
  statusLabelId?: number
  statusLabel?: TodoStatusLabelInfo
}

export const priorityBorder: Record<string, string> = {
  URGENT: 'border-l-4 border-l-red-600',
  HIGH: 'border-l-4 border-l-red-400',
  MEDIUM: 'border-l-4 border-l-yellow-400',
  LOW: 'border-l-4 border-l-green-400',
}
const PRIORITIES = ['LOW', 'MEDIUM', 'HIGH', 'URGENT']
/** 優先度の表示名。辞書に無い値はコードのまま返す。 */
export function todoPriorityLabel(priority: string, t: (key: string) => string): string {
  return PRIORITIES.includes(priority) ? t(`todo.priorityValue.${priority}`) : priority
}
export const priorityClass: Record<string, string> = {
  URGENT: 'bg-red-600 text-white',
  HIGH: 'bg-red-100 text-red-600 dark:bg-red-900/30 dark:text-red-400',
  MEDIUM: 'bg-yellow-100 text-yellow-600 dark:bg-yellow-900/30 dark:text-yellow-400',
  LOW: 'bg-green-100 text-green-600 dark:bg-green-900/30 dark:text-green-400',
}

const BUCKETS = Object.keys(SYSTEM_LABEL_ID) as TodoStatusLabelBucket[]
/** SYSTEM 既定ラベル。表示名は todoStatusLabelName が id から訳すので name は使われない。 */
function systemLabel(bucket: TodoStatusLabelBucket): TodoStatusLabelInfo {
  return { id: SYSTEM_LABEL_ID[bucket], name: bucket, bucket, color: BUCKET_DEFAULT_COLOR[bucket] }
}

export function useTodoList() {
  const todoApi = useTodoApi()
  const teamStore = useTeamStore()
  const orgStore = useOrganizationStore()
  const notification = useNotification()
  const errorReport = useErrorReport()
  const { showUndoToast } = useUndoToast()
  const { t } = useI18n()
  const { formatDate } = useDatetime()

  const todos = ref<MyTodo[]>([])
  const loading = ref(true)
  const loadError = ref<unknown>(null)
  /** 取得の通し番号と、一覧へ反映済みの取得の番号。新しい取得を反映した後に届いた古い応答は捨てる。 */
  let loadSeq = 0
  let appliedSeq = 0
  /** 状態変更・削除の回数。取得の間に増えていたら、その応答は変更前の内容かもしれないので取り直す。 */
  let mutations = 0
  const scopeTab = ref<'all' | 'personal' | 'team' | 'organization'>('all')

  // localStorage で状態を永続化（ブラウザ再起動後も維持）
  const SHOW_COMPLETED_KEY = 'mannschaft:todo:showCompleted'
  const showCompleted = ref<boolean>(
    typeof localStorage !== 'undefined'
      ? localStorage.getItem(SHOW_COMPLETED_KEY) === 'true'
      : false,
  )

  // 変更時に保存
  watch(showCompleted, (val) => {
    if (typeof localStorage !== 'undefined') {
      localStorage.setItem(SHOW_COMPLETED_KEY, String(val))
    }
  })

  const teamNameMap = computed(() =>
    Object.fromEntries(teamStore.myTeams.map((t) => [t.id, t.nickname1 || t.name])),
  )
  const orgNameMap = computed(() =>
    Object.fromEntries(orgStore.myOrganizations.map((o) => [o.id, o.nickname1 || o.name])),
  )

  function scopeDisplayName(todo: MyTodo): string {
    if (todo.scopeType === 'PERSONAL') return t('todo_page.scope.personal')
    if (todo.scopeType === 'TEAM' && todo.scopeId) return teamNameMap.value[todo.scopeId] ?? t('todo_page.scope.team')
    if (todo.scopeType === 'ORGANIZATION' && todo.scopeId)
      return orgNameMap.value[todo.scopeId] ?? t('todo_page.scope.organization')
    return ''
  }

  function scopeColor(scopeType: string): string {
    if (scopeType === 'PERSONAL')
      return 'bg-blue-100 text-blue-700 dark:bg-blue-900/30 dark:text-blue-400'
    if (scopeType === 'TEAM')
      return 'bg-green-100 text-green-700 dark:bg-green-900/30 dark:text-green-400'
    return 'bg-purple-100 text-purple-700 dark:bg-purple-900/30 dark:text-purple-400'
  }

  const baseTodos = computed(() => {
    let list = todos.value
    if (scopeTab.value !== 'all') {
      list = list.filter((t) => t.scopeType === scopeTab.value.toUpperCase())
    }
    if (!showCompleted.value) {
      list = list.filter((t) => t.status !== 'COMPLETED')
    }
    return list
  })

  const progress = computed(() => {
    const base =
      scopeTab.value === 'all'
        ? todos.value
        : todos.value.filter((t) => t.scopeType === scopeTab.value.toUpperCase())
    const total = base.length
    const completed = base.filter((t) => t.status === 'COMPLETED').length
    return { total, completed, pct: total === 0 ? 0 : Math.round((completed / total) * 100) }
  })

  const listGroups = computed<ListGroup[]>(() => {
    const today = new Date()
    today.setHours(0, 0, 0, 0)
    const tomorrow = new Date(today)
    tomorrow.setDate(tomorrow.getDate() + 1)
    const nextWeek = new Date(today)
    nextWeek.setDate(nextWeek.getDate() + 7)

    const active = baseTodos.value.filter((t) => t.status !== 'COMPLETED')

    const overdue = active.filter((t) => t.dueDate && new Date(t.dueDate) < today)
    const todayItems = active.filter((t) => {
      if (!t.dueDate) return false
      const d = new Date(t.dueDate)
      return d >= today && d < tomorrow
    })
    const thisWeek = active.filter((t) => {
      if (!t.dueDate) return false
      const d = new Date(t.dueDate)
      return d >= tomorrow && d < nextWeek
    })
    const later = active.filter((t) => {
      if (!t.dueDate) return false
      return new Date(t.dueDate) >= nextWeek
    })
    const noDue = active.filter((t) => !t.dueDate)
    const completed = showCompleted.value
      ? baseTodos.value.filter((t) => t.status === 'COMPLETED')
      : []

    return [
      {
        key: 'overdue',
        label: t('todo_page.group.overdue'),
        icon: 'pi pi-exclamation-circle',
        color: 'text-red-500',
        headerBg: 'bg-red-50 dark:bg-red-900/10',
        todos: overdue,
      },
      {
        key: 'today',
        label: t('todo_page.group.today'),
        icon: 'pi pi-sun',
        color: 'text-orange-500',
        headerBg: 'bg-orange-50 dark:bg-orange-900/10',
        todos: todayItems,
      },
      {
        key: 'week',
        label: t('todo_page.group.week'),
        icon: 'pi pi-calendar',
        color: 'text-blue-500',
        headerBg: 'bg-blue-50 dark:bg-blue-900/10',
        todos: thisWeek,
      },
      {
        key: 'later',
        label: t('todo_page.group.later'),
        icon: 'pi pi-clock',
        color: 'text-surface-500',
        headerBg: 'bg-surface-100 dark:bg-surface-700',
        todos: later,
      },
      {
        key: 'nodue',
        label: t('todo_page.group.no_due'),
        icon: 'pi pi-minus',
        color: 'text-surface-400',
        headerBg: 'bg-surface-100 dark:bg-surface-700',
        todos: noDue,
      },
      {
        key: 'done',
        label: t('todo_page.group.done'),
        icon: 'pi pi-check-circle',
        color: 'text-green-500',
        headerBg: 'bg-green-50 dark:bg-green-900/10',
        todos: completed,
      },
    ].filter((g) => g.todos.length > 0)
  })

  const kanbanCols = computed<KanbanCol[]>(() => [
    {
      status: 'OPEN',
      label: t('todo_page.status.OPEN'),
      color: 'bg-surface-100 dark:bg-surface-700',
      headerColor: 'text-surface-600 dark:text-surface-300',
      todos: baseTodos.value.filter((t) => t.status === 'OPEN'),
    },
    {
      status: 'IN_PROGRESS',
      label: t('todo_page.status.IN_PROGRESS'),
      color: 'bg-blue-50 dark:bg-blue-900/10',
      headerColor: 'text-blue-600',
      todos: baseTodos.value.filter((t) => t.status === 'IN_PROGRESS'),
    },
    {
      status: 'COMPLETED',
      label: t('todo_page.status.COMPLETED'),
      color: 'bg-green-50 dark:bg-green-900/10',
      headerColor: 'text-green-600',
      todos: baseTodos.value.filter((t) => t.status === 'COMPLETED'),
    },
  ])

  /** 一覧を取得して反映する。取得の間に状態変更・削除があれば、その変更を含む内容になるまで取り直す。 */
  async function fetchTodos(seq: number) {
    let readAt: number
    let items: MyTodo[]
    do {
      readAt = mutations
      items = (await todoApi.getMyTodos()).data as unknown as MyTodo[]
      if (seq < appliedSeq) return
    } while (readAt !== mutations)
    appliedSeq = seq
    loadError.value = null
    // Wave 1 DTO刷新: ネスト構造から旧フラットフィールドへ正規化マッピング（後方互換）
    // slug 根治: scope.scopeSlug を scopeSlug フラットフィールドに引き継ぐ
    todos.value = items.map((item) => ({
      ...item,
      scopeType: item.scope?.scopeType ?? item.scopeType ?? '',
      scopeId: item.scope?.scopeId ?? item.scopeId ?? null,
      scopeSlug: item.scope?.scopeSlug ?? item.scopeSlug ?? null,
      status: item.status ?? '',
      priority: item.priority ?? '',
      statusLabel: item.statusLabel ?? null,
      dueDate: item.schedule?.dueDate ?? item.dueDate ?? null,
      daysRemaining: item.schedule?.daysRemaining ?? item.daysRemaining ?? null,
      startDate: item.content?.startDate ?? item.startDate ?? null,
    }))
  }

  /**
   * TODO 一覧を取得する。
   *
   * @param options.silent true の場合、`loading.value` をトグルせず、
   *   背後でデータだけを差し替える。`PageLoading` の発動による全画面ちらつきを避けたい
   *   場面（ラベル変更後の同期取得など）で使用する。
   */
  async function load(options: { silent?: boolean } = {}) {
    const silent = options.silent === true
    const seq = ++loadSeq
    if (!silent) {
      loading.value = true
      loadError.value = null
    }
    try {
      await Promise.all([
        fetchTodos(seq),
        teamStore.myTeams.length === 0 ? teamStore.fetchMyTeams() : Promise.resolve(),
        orgStore.myOrganizations.length === 0 ? orgStore.fetchMyOrganizations() : Promise.resolve(),
      ])
    } catch (error) {
      errorReport.captureQuiet(error, { context: 'todos.load' })
      // より新しい取得が反映済みか、これから結果を出すなら、古い取得の失敗は画面に影響しない
      if (seq < appliedSeq || (silent && seq !== loadSeq)) return
      // silent モードのときは既存の todos を維持し、最新でないことだけ知らせる
      if (silent) {
        notification.error(t('todo_page.notice.refresh_failed'))
      } else {
        todos.value = []
        loadError.value = error
      }
    } finally {
      if (!silent) {
        loading.value = false
      }
    }
  }

  /**
   * ステータス変更
   *
   * F02.3.1: status または statusLabelId（あるいは両方）で更新できる。
   * 後方互換のため文字列を受け取った場合は status として扱う。
   *
   * 成功したら、再取得を待たずに状態と札を一緒に反映する。
   */
  async function changeStatus(todo: MyTodo, payload: string | TodoStatusChange) {
    const { statusLabel, ...body } = typeof payload === 'string' ? { status: payload } as TodoStatusChange : payload
    try {
      await todoApi.changeTodoStatusById(todo.scopeType, todo.scopeSlug, todo.id, body)
    } catch {
      notification.error(t('todo_page.notice.status_update_failed'))
      return
    }
    mutations++
    // 待っている間に再取得で差し替わっていても、いま表示している行へ反映する
    const row = todos.value.find(item => item.id === todo.id) ?? todo
    const systemBucket = BUCKETS.find(bucket => SYSTEM_LABEL_ID[bucket] === body.statusLabelId)
    const label = statusLabel ?? (systemBucket && systemLabel(systemBucket))
    if (label) {
      row.status = label.bucket
      row.statusLabel = label
    } else if (body.status) {
      const status = body.status
      const bucket = BUCKETS.find(item => item === status)
      row.status = status
      // BE と同じく、同じバケットの独自ラベルは保ち、食い違うときだけ SYSTEM 既定に戻す
      if (row.statusLabel?.bucket !== status) row.statusLabel = bucket ? systemLabel(bucket) : null
    }
    // ラベル変更は背後で一覧を取り直して BE と揃える（失敗は load が知らせる）
    if (body.statusLabelId !== undefined) await load({ silent: true })
  }

  function nextStatus(current: string): string {
    if (current === 'OPEN') return 'IN_PROGRESS'
    if (current === 'IN_PROGRESS') return 'COMPLETED'
    return 'OPEN'
  }

  function nextStatusLabel(current: string): string {
    if (current === 'OPEN') return t('todo_page.next.IN_PROGRESS')
    if (current === 'IN_PROGRESS') return t('todo_page.next.COMPLETED')
    return t('todo_page.next.OPEN')
  }

  function isOverdue(todo: MyTodo): boolean {
    return !!todo.dueDate && (todo.daysRemaining ?? 0) < 0 && todo.status !== 'COMPLETED'
  }

  /** 削除の応答を待っている TODO。 */
  const deleting = new Set<number>()

  // ADHD 配慮 AC-16: 確認ダイアログを廃止し、即時削除 + Undo Toast に置換する。
  // 個人 TODO は論理削除なので、Undo で restore EP を叩けば一覧に復活する。
  // 個人 TODO 専用。チーム・組織の行には TodoListView が削除ボタンを出さない。
  async function deleteTodo(todo: MyTodo) {
    // 応答を待つ間の連打で同じ TODO を二重に消しに行くと、消えたのに失敗と出る
    if (deleting.has(todo.id)) return
    deleting.add(todo.id)
    try {
      await todoApi.deletePersonalTodo(todo.id).catch((error: unknown) => {
        // 404 はもう消えている（前回の応答だけが届かなかった場合を含む）ので、削除できたものとして扱う
        if (getLoadErrorHttpStatus(error) !== 404) throw error
      })
      mutations++
      // 楽観更新: ローカルから即時除去
      todos.value = todos.value.filter((t) => t.id !== todo.id)
      offerUndo(todo, t('todo.list.deletedToast'), 'info')
    } catch {
      // 一覧から除くのは成功した後なので、失敗時に戻すものは無い
      notification.error(t('todo.list.deleteFailed'))
    } finally {
      deleting.delete(todo.id)
    }
  }

  function offerUndo(todo: MyTodo, summary: string, severity: 'info' | 'error') {
    showUndoToast({
      summary,
      // 続けて消したときに、どの通知がどの TODO を戻すのか分かるようにする
      detail: todo.content?.title,
      undoLabel: t('button.undo'),
      severity,
      onUndo: async () => {
        try {
          await todoApi.restorePersonalTodo(todo.id)
        } catch (error) {
          if (getLoadErrorHttpStatus(error) !== 404) {
            // 戻す手段はこの通知だけなので、失敗したらやり直せるように出し直す
            offerUndo(todo, t('todo.list.restoreFailed'), 'error')
            return
          }
          // 404 は、前回の応答だけが届かず既に戻っているか、戻す対象がもう無い。一覧を取り直して見分ける
          await load({ silent: true })
          if (todos.value.some((row) => row.id === todo.id)) notification.success(t('todo.list.restoredToast'))
          else notification.error(t('todo.list.restoreFailed'))
          return
        }
        notification.success(t('todo.list.restoredToast'))
        await load({ silent: true })
      },
    })
  }

  return {
    todos,
    loading,
    loadError,
    scopeTab,
    showCompleted,
    progress,
    listGroups,
    kanbanCols,
    load,
    changeStatus,
    deleteTodo,
    nextStatus,
    nextStatusLabel,
    scopeDisplayName,
    scopeColor,
    formatDate,
    isOverdue,
  }
}
