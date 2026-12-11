import { describe, expect, it, vi } from 'vitest'
import { createClosedRouteUrlKeeper, isExtendedScopeClosureError } from '~/utils/closedRouteUrl'

/**
 * 先行リリース A4-1 T5（CMP-261201-2347）: SPA 内遷移で閉鎖したとき、アドレスバーの URL を閉鎖したページに合わせる。
 *
 * クライアント middleware の fatal エラーでは、Nuxt はルーターの遷移を中断して表示だけをエラーにする。
 * - クリック（push）: Nuxt の pushErroredRoute が URL を遷移先へ書き換える。ただしハイドレーション中は書き換えない
 * - 戻る／進む（popstate）: ブラウザは遷移先へ移っているが、vue-router が中断を受けて go(-delta) で遷移元へ巻き戻す
 * keeper はこの 2 つの穴を埋め、閉鎖表示中の URL を常に閉鎖したページにする。
 * 戻る／進むは、vue-router の履歴リスナー（onPopStateStart。listeners を止めた巻き戻し・keeper 自身の go では呼ばれない）と
 * window の popstate リスナー（onPopStateEnd。毎回呼ばれる）の 2 段で受ける。
 */

/** vue-router の RouterHistory のうち keeper が使う部分の偽物。location・state.position を持つ履歴スタック。 */
function fakeHistory(initial: string[], index: number) {
  const entries = [...initial]
  let i = index
  const h = {
    get location() {
      return entries[i]!
    },
    get state() {
      return { position: i }
    },
    push: vi.fn((to: string) => {
      entries.splice(i + 1)
      entries.push(to)
      i += 1
    }),
    go: vi.fn((delta: number, _triggerListeners?: boolean) => {
      i += delta
    }),
    /** ブラウザの戻る／進む（vue-router の popstate 処理で location・state が更新された直後の状態にする）。 */
    browserGo(delta: number) {
      i += delta
    },
    entries,
  }
  return h
}

const closure = Object.assign(new Error('closed'), {
  statusCode: 404,
  data: { reason: 'FEATURE_DISABLED' },
})
const other = Object.assign(new Error('other'), { statusCode: 404, data: { reason: 'OTHER' } })

describe('isExtendedScopeClosureError', () => {
  it('data.reason が FEATURE_DISABLED のエラーだけを閉鎖とみなす', () => {
    expect(isExtendedScopeClosureError(closure)).toBe(true)
    expect(isExtendedScopeClosureError(other)).toBe(false)
    expect(isExtendedScopeClosureError(new Error('x'))).toBe(false)
    expect(isExtendedScopeClosureError(null)).toBe(false)
  })
})

describe('createClosedRouteUrlKeeper', () => {
  it('クリックで閉鎖し URL が遷移元のまま（ハイドレーション中）なら、閉鎖したページを履歴へ積む', () => {
    const history = fakeHistory(['/dashboard'], 0)
    const keeper = createClosedRouteUrlKeeper(history)

    keeper.onNavigationError(closure, '/jobs')

    expect(history.push).toHaveBeenCalledWith('/jobs')
    expect(history.location).toBe('/jobs')
  })

  it('クリックで閉鎖し Nuxt が既に URL を書き換えていれば、二重に積まない', () => {
    const history = fakeHistory(['/', '/pricing'], 1)
    const keeper = createClosedRouteUrlKeeper(history)

    keeper.onNavigationError(closure, '/pricing')

    expect(history.push).not.toHaveBeenCalled()
    expect(history.go).not.toHaveBeenCalled()
  })

  it('「進む」で閉鎖したページへ戻ると、vue-router の巻き戻しの後に URL を閉鎖したページへ戻す（履歴は積まない）', () => {
    const history = fakeHistory(['/', '/pricing'], 0)
    const keeper = createClosedRouteUrlKeeper(history)

    // 進む。閉鎖状態が取得済みだと、vue-router の popstate 処理の中（マイクロタスク）で guard が失敗し、
    // onError は popstate の後段リスナーより先に来る（実機で観測した順序）。
    history.browserGo(1)
    keeper.onPopStateStart()
    keeper.onNavigationError(closure, '/pricing')
    keeper.onPopStateEnd()
    expect(history.go).not.toHaveBeenCalled()
    // vue-router が go(-1, false) で遷移元へ巻き戻した popstate（listeners は止まっているので後段だけ）
    history.browserGo(-1)
    keeper.onPopStateEnd()

    expect(history.go).toHaveBeenCalledWith(1, false)
    expect(history.location).toBe('/pricing')
    expect(history.push).not.toHaveBeenCalled()
    expect(history.entries).toEqual(['/', '/pricing'])

    // keeper 自身の go による popstate（listeners を止めているので後段だけ）は、利用者の操作として扱わない
    keeper.onPopStateEnd()
    expect(history.go).toHaveBeenCalledTimes(1)
  })

  it('閉鎖状態の取得待ちで guard の失敗が popstate の後になっても、戻る／進むとして扱う', () => {
    const history = fakeHistory(['/', '/pricing'], 0)
    const keeper = createClosedRouteUrlKeeper(history)

    history.browserGo(1)
    keeper.onPopStateStart()
    keeper.onPopStateEnd()
    keeper.onNavigationError(closure, '/pricing')
    history.browserGo(-1)
    keeper.onPopStateEnd()

    expect(history.go).toHaveBeenCalledWith(1, false)
    expect(history.push).not.toHaveBeenCalled()
  })

  it('閉鎖でないエラーでは URL に触れない', () => {
    const history = fakeHistory(['/dashboard'], 0)
    const keeper = createClosedRouteUrlKeeper(history)

    keeper.onNavigationError(other, '/teams/x/missing')
    keeper.onPopStateStart()
    keeper.onPopStateEnd()

    expect(history.push).not.toHaveBeenCalled()
    expect(history.go).not.toHaveBeenCalled()
  })

  it('遷移が完了したら「戻る／進む」の記録を捨てる（後のクリックによる閉鎖を popstate と取り違えない）', () => {
    const history = fakeHistory(['/', '/pricing', '/'], 1)
    const keeper = createClosedRouteUrlKeeper(history)

    history.browserGo(1)
    keeper.onPopStateStart()
    keeper.onPopStateEnd()
    keeper.onNavigationSettled()
    // その後、別の閉鎖ページへのクリック（ハイドレーション中で URL が書き換わっていない）
    keeper.onNavigationError(closure, '/jobs')

    expect(history.push).toHaveBeenCalledWith('/jobs')
  })

  it('初回表示（SSR の閉鎖をハイドレーション）で URL が閉鎖ページを指しているなら何もしない', () => {
    const history = fakeHistory(['/pricing'], 0)
    const keeper = createClosedRouteUrlKeeper(history)

    keeper.onNavigationError(closure, '/pricing')
    keeper.onPopStateStart() // 後の利用者の「戻る」
    keeper.onPopStateEnd()

    expect(history.push).not.toHaveBeenCalled()
    expect(history.go).not.toHaveBeenCalled()
  })
})
