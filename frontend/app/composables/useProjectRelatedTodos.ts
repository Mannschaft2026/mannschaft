import type { TodoResponse } from '~/types/todo'

/**
 * チーム・組織のプロジェクト詳細に出す関連タスク。プロジェクトを見られても TODO は見られない人（サポーター）が居るので、
 * プロジェクト本体とは別に取得し、失敗しても投げずに {@code error} へ残す（画面全体を止めない・0件に見せない）。
 */
export function useProjectRelatedTodos(fetchTodos: () => Promise<{ data: TodoResponse[] }>) {
  const errorReport = useErrorReport()
  const todos = ref<TodoResponse[]>([])
  const loading = ref(false)
  const error = shallowRef<unknown>(null)
  /** 見られない人か。再試行しても変わらないので、取得失敗とは分けて伝える */
  const denied = computed(() => getLoadErrorHttpStatus(error.value) === 403)

  async function load() {
    loading.value = true
    try {
      todos.value = (await fetchTodos()).data ?? []
      error.value = null
    }
    catch (e) {
      todos.value = []
      error.value = e
      if (!denied.value) errorReport.captureQuiet(e, { context: 'project.relatedTodos' })
    }
    finally {
      loading.value = false
    }
  }

  return { todos, loading, error, denied, load }
}
