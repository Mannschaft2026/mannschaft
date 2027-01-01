/** setTimeout の上限（約24.8日）を超える値は即時発火になるため、上限で切る。 */
const MAX_TIMEOUT_MS = 2_147_483_647

/** 指定の時刻を過ぎたか。過ぎた瞬間に切り替わる。時刻が無い・解釈できないときは false。 */
export function useHasPassed(time: () => string | undefined) {
  const passed = ref(Date.parse(time() ?? '') <= Date.now())
  let timer: ReturnType<typeof setTimeout> | null = null

  function schedule(): void {
    if (timer !== null) clearTimeout(timer)
    const end = Date.parse(time() ?? '')
    const rest = end - Date.now()
    passed.value = rest <= 0
    timer = rest > 0 ? setTimeout(schedule, Math.min(rest, MAX_TIMEOUT_MS)) : null
  }

  onMounted(() => {
    watch(time, schedule, { immediate: true })
  })
  onBeforeUnmount(() => {
    if (timer !== null) clearTimeout(timer)
  })
  return passed
}
