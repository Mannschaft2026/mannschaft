/**
 * 一覧を持つ画面の、開いているダイアログの保持（陣 A4-7 T8a。CMP-261217-2355）。チーム・組織・管理の 3 画面で使う。
 *
 * 不変条件: 入力を捨ててよいのは、対象が変わった・操作権限を失ったことが確定したときだけ（閉じる理由の対応表は
 * `useDialogDismissal`）。一覧や操作可否の取得の一時的な失敗は、どちらも確定していない。その間は `interrupted` にする。
 * 画面はダイアログを隠して（取得失敗の表示と再試行を操作できるようにする）入力を保ち、取り直せてから照合する。
 * 権限喪失・対象消失（403・404）は一時的な失敗と必ず区別する（`loadError` は省けない）。
 */
import { getLoadErrorHttpStatus } from '~/utils/loadError'
import { AccessLostError } from '~/utils/joinFetches'
import type { GrantState } from '~/composables/usePermissionGroupList'

export function useDialogRetention(input: {
  loadFailed: Readonly<Ref<boolean>>
  loadError: Readonly<Ref<unknown>>
  /** 一覧と同じ取得で確かめた操作可否（確かめていなければ undefined）。 */
  grant: () => GrantState | undefined
  /** 取得の途中で喪失が確定した回数（`usePermissionGroupList`）。取得の結末を待たずに入力を捨てる。 */
  losses: Readonly<Ref<number>>
  /** 画面の外枠が操作権限の喪失を示している。 */
  revoked?: () => boolean
  generation: Readonly<Ref<number>>
  /** 操作権限を失った。`explained` は、画面の取得失敗の表示が理由になる（別に知らせない）。 */
  onLost: (explained: boolean) => void
  /** 一覧と操作可否を確かめられた（ここで対象と照合する）。 */
  onConfirmed: () => void
}) {
  const interrupted = ref(false)
  function lost(explained: boolean) {
    interrupted.value = false
    input.onLost(explained)
  }
  watch(input.losses, () => lost(false), { flush: 'sync' })
  watch([input.loadFailed, input.loadError, input.grant, input.generation, () => input.revoked?.() === true], () => {
    const failed = input.loadFailed.value
    if (input.revoked?.()) return lost(failed)
    const grant = input.grant()
    // 操作不可の確定は、一覧の一時的な失敗より優先する（一覧と同じ取得でも、再確認だけでも）。
    if (grant === 'readonly' || input.loadError.value instanceof AccessLostError) return lost(false)
    if (failed) {
      const status = getLoadErrorHttpStatus(input.loadError.value)
      if (status === 403 || status === 404) return lost(true)
      interrupted.value = true
      return
    }
    if (grant === 'failed') interrupted.value = true
    else if (grant === 'editable') {
      interrupted.value = false
      input.onConfirmed()
    }
  })
  return interrupted
}

/** 中断の間、一覧から引けなくなった対象を、最後に引けた行のまま持つ。 */
export function useRetainedRow<T extends { id: number }>(
  rows: () => readonly T[],
  id: Readonly<Ref<number | null>>,
  interrupted: Readonly<Ref<boolean>>,
) {
  let last: T | null = null
  const found = computed(() => rows().find(row => row.id === id.value) ?? null)
  watch(found, (row) => {
    if (row) last = row
  }, { immediate: true, flush: 'sync' })
  return computed(() => found.value ?? (interrupted.value && last?.id === id.value ? last : null))
}
