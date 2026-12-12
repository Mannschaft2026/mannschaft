import { describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'
import {
  createClosedRouteUrlKeeper,
  createRouteFullPathNormalizer,
  isExtendedScopeClosureError,
} from '~/utils/closedRouteUrl'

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

/** vue-router の正規化の模擬（クエリの空白は `+`）。生の URL と to.fullPath の文字列がずれる場合を作る。 */
const normalize = (path: string) => path.replaceAll('%20', '+')
const click = (toFullPath: string) => ({ toFullPath, initial: false })

function setup(initial: string[], index: number) {
  const history = fakeHistory(initial, index)
  const keeper = createClosedRouteUrlKeeper({ history, normalize })
  return { history, keeper }
}

describe('createClosedRouteUrlKeeper', () => {
  it('クリックで閉鎖し URL が遷移元のまま（ハイドレーション中）なら、閉鎖したページを履歴へ積む', () => {
    const { history, keeper } = setup(['/dashboard'], 0)

    keeper.onNavigationError(closure, click('/jobs'))

    expect(history.push).toHaveBeenCalledWith('/jobs')
    expect(history.location).toBe('/jobs')
  })

  it('クリックで閉鎖し Nuxt が既に URL を書き換えていれば、二重に積まない（比較は正規化した値どうし）', () => {
    const { history, keeper } = setup(['/', '/pricing?ref=a%20b'], 1)

    keeper.onNavigationError(closure, click('/pricing?ref=a+b'))

    expect(history.push).not.toHaveBeenCalled()
    expect(history.go).not.toHaveBeenCalled()
  })

  it('初回ナビゲーション（直打ち）の閉鎖では、生 URL と fullPath の文字列がずれても履歴を積まない', () => {
    // /pricing?ref=a%20b を直打ち → 閉鎖。ここで積むと、戻ったときに vue-router が毎回巻き戻して閉鎖ページから出られない。
    const { history, keeper } = setup(['/', '/pricing?ref=a%20b'], 1)

    keeper.onNavigationError(closure, { toFullPath: '/pricing?ref=a+b', initial: true })
    // 直打ち後の「戻る」
    history.browserGo(-1)
    keeper.onPopStateStart('/')
    keeper.onNavigationSettled()
    keeper.onPopStateEnd()

    expect(history.push).not.toHaveBeenCalled()
    expect(history.go).not.toHaveBeenCalled()
    expect(history.entries).toEqual(['/', '/pricing?ref=a%20b'])
    expect(history.location).toBe('/')
  })

  it('「進む」で閉鎖したページへ戻ると、vue-router の巻き戻しの後に URL を閉鎖したページへ戻す（履歴は積まない）', () => {
    const { history, keeper } = setup(['/', '/pricing'], 0)

    // 進む。閉鎖状態が取得済みだと、vue-router の popstate 処理の中（マイクロタスク）で guard が失敗し、
    // onError は popstate の後段リスナーより先に来る（実機で観測した順序）。
    history.browserGo(1)
    keeper.onPopStateStart('/pricing')
    keeper.onNavigationError(closure, click('/pricing'))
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
    const { history, keeper } = setup(['/', '/pricing'], 0)

    history.browserGo(1)
    keeper.onPopStateStart('/pricing')
    keeper.onPopStateEnd()
    keeper.onNavigationError(closure, click('/pricing'))
    history.browserGo(-1)
    keeper.onPopStateEnd()

    expect(history.go).toHaveBeenCalledWith(1, false)
    expect(history.push).not.toHaveBeenCalled()
  })

  it('戻る／進むの最中に割り込んだ別の遷移が閉鎖しても、戻る／進むの閉鎖と取り違えない（次の「戻る」を取り消さない）', () => {
    const { history, keeper } = setup(['/', '/a', '/dashboard'], 2)

    history.browserGo(-1) // 戻る（/a へ）
    keeper.onPopStateStart('/a')
    keeper.onPopStateEnd()
    // その遷移が終わる前にクリックで /jobs へ（閉鎖。Nuxt は URL を積まない状況）
    keeper.onNavigationError(closure, click('/jobs'))
    expect(history.push).toHaveBeenCalledWith('/jobs')

    // 利用者の次の「戻る」
    history.browserGo(-1)
    keeper.onPopStateStart('/a')
    keeper.onNavigationSettled()
    keeper.onPopStateEnd()
    expect(history.go).not.toHaveBeenCalled()
  })

  it('戻る／進むの guard がリダイレクトし、その先が閉鎖しても、戻る／進むの閉鎖と取り違えない', () => {
    const { history, keeper } = setup(['/', '/old-slug'], 1)

    history.browserGo(-1)
    keeper.onPopStateStart('/')
    // guard が / → /jobs へリダイレクトし、/jobs が閉鎖（Nuxt の pushErroredRoute が /jobs を積んだ後）
    history.push('/jobs')
    history.push.mockClear()
    keeper.onNavigationError(closure, click('/jobs'))
    keeper.onPopStateEnd()

    // 利用者の次の「戻る」
    history.browserGo(-1)
    keeper.onPopStateStart('/')
    keeper.onNavigationSettled()
    keeper.onPopStateEnd()
    expect(history.go).not.toHaveBeenCalled()
    expect(history.push).not.toHaveBeenCalled()
  })

  it('巻き戻しが起きないまま待っている戻し先は、利用者の次の戻る／進むで捨てる', () => {
    const { history, keeper } = setup(['/', '/pricing'], 0)

    history.browserGo(1)
    keeper.onPopStateStart('/pricing')
    keeper.onNavigationError(closure, click('/pricing'))
    keeper.onPopStateEnd() // armed。ここで vue-router の巻き戻しが起きなかったとする

    history.browserGo(-1) // 利用者の「戻る」
    keeper.onPopStateStart('/')
    keeper.onNavigationSettled()
    keeper.onPopStateEnd()

    expect(history.go).not.toHaveBeenCalled()
    expect(history.location).toBe('/')
  })

  it('閉鎖でないエラーでは URL に触れない', () => {
    const { history, keeper } = setup(['/dashboard'], 0)

    keeper.onNavigationError(other, click('/teams/x/missing'))
    keeper.onPopStateStart('/dashboard')
    keeper.onPopStateEnd()

    expect(history.push).not.toHaveBeenCalled()
    expect(history.go).not.toHaveBeenCalled()
  })

  it('遷移が完了したら「戻る／進む」の記録を捨てる（後のクリックによる閉鎖を popstate と取り違えない）', () => {
    const { history, keeper } = setup(['/', '/jobs', '/'], 1)

    history.browserGo(1)
    keeper.onPopStateStart('/')
    keeper.onPopStateEnd()
    keeper.onNavigationSettled()
    // その後、別の閉鎖ページへのクリック（ハイドレーション中で URL が書き換わっていない）
    keeper.onNavigationError(closure, click('/jobs'))

    expect(history.push).toHaveBeenCalledWith('/jobs')
  })
})

describe('createRouteFullPathNormalizer（実際の vue-router で）', () => {
  function realRouter() {
    return createRouter({
      history: createMemoryHistory(),
      routes: [{ path: '/:all(.*)*', component: { render: () => null } }],
    })
  }

  it('生の URL（%20）と、オブジェクトで遷移したときの to.fullPath（+）を同じ値にする', () => {
    const router = realRouter()
    const normalize = createRouteFullPathNormalizer(router)
    const raw = '/pricing?ref=a%20b'
    // Nuxt の app:created は router.replace({ ...resolvedInitialRoute }) で遷移し、to.fullPath はクエリを組み直した値になる。
    const toFullPath = router.resolve({ path: '/pricing', query: { ref: 'a b' } }).fullPath
    // 文字列の resolve は fullPath を組み直さない（これを比較に使うと、直打ちの閉鎖で URL を積んでしまう）。
    expect(router.resolve(raw).fullPath).not.toBe(toFullPath)
    expect(normalize(raw)).toBe(normalize(toFullPath))
    expect(normalize('/pricing?ref=a+b#x')).toBe(normalize('/pricing?ref=a%20b#x'))
    expect(normalize('/teams/fc-u-18/shifts')).toBe('/teams/fc-u-18/shifts')
  })

  it('直打ち（URL は %20）を Nuxt が組み直した to.fullPath（+）で閉鎖しても、URL を積まない', () => {
    const router = realRouter()
    const history = fakeHistory(['/', '/pricing?ref=a%20b'], 1)
    const keeper = createClosedRouteUrlKeeper({
      history,
      normalize: createRouteFullPathNormalizer(router),
    })
    const toFullPath = router.resolve({ path: '/pricing', query: { ref: 'a b' } }).fullPath
    keeper.onNavigationError(closure, { toFullPath, initial: false })
    expect(history.push).not.toHaveBeenCalled()
  })

  it('文字列で push した生の to.fullPath（%20）でも、URL が既に遷移先なら積まない', () => {
    const router = realRouter()
    const history = fakeHistory(['/', '/pricing?ref=a+b'], 1)
    const keeper = createClosedRouteUrlKeeper({
      history,
      normalize: createRouteFullPathNormalizer(router),
    })
    keeper.onNavigationError(closure, { toFullPath: '/pricing?ref=a%20b', initial: false })
    expect(history.push).not.toHaveBeenCalled()
  })
})
