<script setup lang="ts">
// 自動 import でも同じ vue-router の関数だが、依存が分かるように明示して import する
import { onBeforeRouteUpdate } from 'vue-router'

definePageMeta({ middleware: 'auth' })

const { t: $t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const postId = Number(route.params.id)
// 著者本人かの判定（CMP-261202-1046）に現在のユーザー ID を使う。管理者レビュー欄は戦役 Z-C1 で撤去済み
const authStore = useAuthStore()

const { getEditablePost, getMyPostIdentity, updateMyPost, publishMyPost, selfReviewPost, autoSave, patchPublicVisible, createPreviewToken, deletePreviewToken } = useBlogApi()
const { success, info, error: showError } = useNotification()
const { buildOffsetDateTimeStr } = useDatetime()
// 複製（CMP-261206-2114）: 状態を問わず出す。保存済みの内容を新しい下書きへ複製し、その編集画面へ移る
const { duplicate, duplicatingId } = useBlogDuplicate()

// 楽観ロック（CMP-261202-1739）: PUT・自動保存は version 必須。409 は競合として通知し、自動保存を止める
const editVersion = useBlogEditVersion({
  update: updateMyPost,
  autoSave,
  onConflict: () => showError($t('blog.post.versionConflict')),
})
const conflict = editVersion.conflict
/** 保存・自動保存・PATCH・プレビュー用リンクの発行/無効化の通信中（待機中を含む）。 */
const editBusy = editVersion.busy

const title = ref(route.query.title ? String(route.query.title) : '')
const body = ref('')
// 取得した要約・カバー画像は画面で編集しないが、保存・自動保存で取得値を送り返して落とさない（CMP-261204-1335）。
// BE は未送信（null）を「変更なし」と解釈して保持する
const excerpt = ref<string | null>(null)
const coverImageUrl = ref<string | null>(null)
const status = ref('DRAFT')
const publicVisible = ref(true)
const scopeType = ref<string | null>(route.query.scopeType ? String(route.query.scopeType) : null)
const scopeId = ref<string | null>(route.query.scopeId ? String(route.query.scopeId) : null)
const rejectionReason = ref<string | null>(null)
// 公開範囲（CMP-261008-1704）。個人ブログの記事だけ選べる。identity は作者専用 API（edit-source）が返す名義。
// 画面で変えた（または匿名の FOLLOWERS_ONLY を PRIVATE に倒した）ときだけ保存で送る。未送信は BE が「変更なし」と解釈する
const visibilityDraft = useBlogVisibilityDraft()
/**
 * 記事の投稿者本人か（load() で記事の scope.authorId と現在のユーザーを比べる）。
 * セルフレビュー（投稿者本人による最終確認）は個人記事の作者だけの操作（CMP-261202-1046。チーム・組織の記事は
 * BE が 409 CMS_008。CMP-261207-0832）。
 */
const isAuthor = ref(false)
const loading = ref(true)
const loadError = ref(false)
const saving = ref(false)
const publishing = ref(false)
const selfReviewing = ref(false)
/** 保存・公開・申請の処理中は公開範囲を変えさせない（処理中の変更が取りこぼされないように） */
const visibilityBusy = computed(() => saving.value || publishing.value || selfReviewing.value)

// 自動保存
const AUTO_SAVE_STORAGE_KEY = 'blog-autosave-enabled'
const AUTO_SAVE_INTERVAL_MS = 30_000
const autoSaveEnabled = ref(true)
const lastAutoSavedAt = ref<Date | null>(null)
/** BE が自動保存を 409 CMS_030（公開中の記事）で拒否した。読み込み直すまで自動保存を止める（CMP-261206-0729）。 */
const autoSaveRejected = ref(false)
/**
 * 公開中（PUBLISHED・ARCHIVED）の記事では自動保存を送らない（CMP-261206-0729）。自動保存は公開中の内容をその場で
 * 書き換えてしまうため。画面の中で状態が変わったとき（公開した直後など）も status から計算し直す。
 * 公開中の記事の更新は「保存」（PUT）だけで行い、BE は編集前の公開版をリビジョンに残す。
 */
const autoSaveSuspended = computed(() => isBlogAutoSaveSuspendedStatus(status.value) || autoSaveRejected.value)
/**
 * 自動保存を止めている理由の案内。PUBLISHED の保存（PUT）は編集前の版を残すが、ARCHIVED の保存は版を作らないので
 * 「履歴に残る」とは書かない。画面上の状態が公開中でないのに BE が CMS_030 を返したとき（古いタブ等）は、
 * 状態が変わっている可能性があるので読み込み直すよう案内する。
 */
const autoSaveSuspendedMessageKey = computed(() => {
  if (status.value === 'ARCHIVED') return 'blog.autoSave.suspendedWhileArchived'
  if (isBlogAutoSaveSuspendedStatus(status.value)) return 'blog.autoSave.suspendedWhilePublished'
  return 'blog.autoSave.suspendedNotice'
})
// 画面上の状態が公開中でなくなったら（下書きに戻した等）、CMS_030 による停止を解く
watch(status, (next) => {
  if (!isBlogAutoSaveSuspendedStatus(next)) autoSaveRejected.value = false
})
let autoSaveTimer: ReturnType<typeof setInterval> | null = null

// 離脱前の確認（CMP-261231-0025）
/** 本文の '.' は空本文の送信値なので同じものとして比べる。 */
const contentOf = (nextTitle: string, nextBody: string) => ({ title: nextTitle, body: nextBody === '.' ? '' : nextBody })
/** 最後に読み込んだ、または保存できた題名・本文。応答時点ではなく送信した時点の値を入れる（待つ間の入力を落とさないため）。 */
const savedContent = ref(contentOf(title.value, body.value))
const contentDirty = computed(() => {
  const current = contentOf(title.value, body.value)
  return current.title !== savedContent.value.title || current.body !== savedContent.value.body
})
/**
 * 最後に読み込んだ、または保存できた公開範囲。読込時は表示に使う値（匿名の FOLLOWERS_ONLY は PRIVATE に倒した後）を
 * 入れるので、倒しただけの状態は利用者の入力に数えない。
 */
const savedVisibility = ref(visibilityDraft.visibility.value)
const unsavedInput = computed(
  () => contentDirty.value || visibilityDraft.visibility.value !== savedVisibility.value,
)
const mediaUploading = ref(false)
/** 変更のない自動保存を送信中か。送信開始時に決めて応答まで固定する（待つ間の入力は unsavedInput が拾う）。 */
const idleAutoSaving = ref(false)
/** 公開後のお知らせ登録の応答待ち中（楽観ロックの対象外なので editVersion の件数に入らない）。 */
const announcing = ref(false)
/** 記事を削除した後は、残った入力を守る意味が無い。 */
const deleted = ref(false)
const needsLeaveConfirm = computed(() =>
  !loading.value && !loadError.value && !deleted.value && (
    unsavedInput.value
    // ログアウト・セッション失効の後は送信の結果を守れないので、通信中だけでは引き止めない
    || (!!authStore.currentUser && (
      mediaUploading.value
      || announcing.value
      || editVersion.pending.value > (idleAutoSaving.value ? 1 : 0)
    ))
  ),
)
const { confirmLeave } = useUnsavedChangesGuard(() => needsLeaveConfirm.value, {
  message: () => $t(unsavedInput.value ? 'common.unsavedChanges.confirmLeave' : 'blog.leaveGuard.pendingConfirm'),
})
// 別の記事の編集画面への遷移はルート離脱にならない（同じルートレコード）ので、ここで確認する
onBeforeRouteUpdate((to, from) => to.params.id === from.params.id || confirmLeave())

/**
 * 直近の保存（PUT）・自動保存の失敗（CMP-261208-0559）。次に保存・自動保存が成功するか読み込み直すまで、画面に出し続ける。
 * invalid は 4xx（本文の字数超過など入力内容を BE が受け付けない）。それ以外（5xx・通信失敗）は時間をおいて保存し直せば
 * 済む可能性があるので、文言を分ける。どちらも入力中の内容は画面に残っている。
 */
const saveFailure = ref<{ kind: 'save' | 'autoSave', invalid: boolean, code?: string } | null>(null)
const saveFailureMessageKey = computed(() => {
  const failure = saveFailure.value
  if (!failure) return null
  // セッション切れ（401）は時間をおいても直らないので、ログインし直す案内にする
  if (!authStore.currentUser) return 'blog.post.sessionEnded'
  // BE の 400 CMS_035（FOLLOWERS_ONLY は実名の個人ブログだけ）は専用の文言で示す
  if (failure.code === 'CMS_035') return 'blog.visibility.followersOnlyNotAllowed'
  if (failure.kind === 'autoSave') return failure.invalid ? 'blog.autoSave.failedInvalid' : 'blog.autoSave.failed'
  return failure.invalid ? 'blog.post.saveInvalid' : 'blog.post.saveFailed'
})

/**
 * 保存・自動保存の失敗を利用者に知らせる。画面内の表示は常に出す。
 * トーストは手動の保存で 4xx・通信失敗のときだけ出す。5xx は useApi が集約トーストを一元的に出すので
 * 画面からは出さない（1 操作で 2 枚にしない。CMP-261125-1951）。自動保存は 30 秒ごとに繰り返すため、トーストは出さない。
 */
function reportSaveFailure(kind: 'save' | 'autoSave') {
  const httpStatus = editVersion.lastErrorStatus.value
  const invalid = httpStatus !== undefined && httpStatus >= 400 && httpStatus < 500
  saveFailure.value = { kind, invalid, code: editVersion.lastErrorCode.value }
  const serverError = httpStatus !== undefined && httpStatus >= 500
  if (kind === 'save' && !serverError && saveFailureMessageKey.value) showError($t(saveFailureMessageKey.value))
}
let disposed = false

function formatTime(date: Date): string {
  return date.toLocaleTimeString(locale.value, { hour: '2-digit', minute: '2-digit', second: '2-digit' })
}

function onAutoSaveToggle() {
  if (typeof localStorage !== 'undefined') {
    localStorage.setItem(AUTO_SAVE_STORAGE_KEY, String(autoSaveEnabled.value))
  }
  if (autoSaveEnabled.value) {
    info($t('blog.autoSave.enabled'))
  } else {
    info($t('blog.autoSave.disabled'))
  }
}

async function runAutoSave() {
  // 未ログイン（ログアウト・失効後に離脱を取り消した状態）で送ると 401 → /login 遷移 → 確認が繰り返される
  if (!authStore.currentUser) return
  if (loadError.value || !autoSaveEnabled.value || autoSaveSuspended.value || saving.value || !postId) return
  if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return
  // 実際に送るときにだけ値が入る（見送り 'skipped' では、送信中の別の自動保存の状態に触れない）
  let sent: ReturnType<typeof contentOf> | undefined
  try {
    const result = await editVersion.runAutoSave(postId, () => {
      idleAutoSaving.value = !contentDirty.value
      sent = contentOf(title.value, body.value)
      return { title: title.value, body: body.value || '.', excerpt: excerpt.value }
    })
    if (result === 'ok') {
      if (sent) savedContent.value = sent
      lastAutoSavedAt.value = new Date()
      saveFailure.value = null
      info($t('blog.autoSave.saved'))
    } else if (result === 'suspended') {
      // 競合ではない（他者の更新は無い）。自動保存だけを止め、保存・公開はそのまま使える
      if (!autoSaveRejected.value) info($t('blog.autoSave.suspendedNotice'))
      autoSaveRejected.value = true
    } else if (result === 'error') {
      reportSaveFailure('autoSave')
    }
  } catch (err) {
    // runAutoSave は通信の失敗を 'error' で返すので、ここへ来るのは本文の組み立て等の想定外の例外だけ。握りつぶさずに知らせる
    console.error('[blog] 自動保存で想定外の例外が発生しました:', err)
    saveFailure.value = { kind: 'autoSave', invalid: false }
  } finally {
    if (sent) idleAutoSaving.value = false
  }
}

// お知らせウィジェット表示フラグ（チーム/組織スコープのみ有効）
const displayInAnnouncement = ref(false)
const isTeamOrOrgScope = computed(
  () => (scopeType.value === 'TEAM' || scopeType.value === 'ORGANIZATION') && !!scopeId.value,
)

/**
 * 公開表示を切り替えられるか。BE は書込の門と同じ判定（チーム・組織の記事はスコープ管理者、個人記事は作者本人）で、
 * 編集画面は書込の門（edit-source）を通った人だけが開けるため、チーム・組織の記事を開けた人には出す（CMP-261207-0832）。
 */
const canTogglePublicVisible = computed(() => isTeamOrOrgScope.value || isAuthor.value)
/** セルフレビューは個人ブログだけの機能（チーム・組織の記事は BE が 409 CMS_008。CMP-261207-0832）。 */
const canSelfReview = computed(() => isAuthor.value && !isTeamOrOrgScope.value)

function onMediaInserted(markdownText: string) {
  body.value = body.value ? `${body.value}\n\n${markdownText}` : markdownText
}

// チーム・組織ページは slug 前提のため、数値 scopeId をそのまま URL にしない。
// 遷移先の slug は記事応答の scope.teamSlug / organizationSlug（BE が記事のスコープから付与する）から作る。
// 閲覧者の所属一覧（/me/teams 等）からは引かない: 所属行の無い管理者やアーカイブ済みチームで引けないため。
const teamSlug = ref<string | null>(null)
const organizationSlug = ref<string | null>(null)

function publishRedirectPath(): string {
  return blogPublishRedirectPath({
    scopeType: scopeType.value,
    teamSlug: teamSlug.value,
    organizationSlug: organizationSlug.value,
  })
}

async function load() {
  loading.value = true
  loadError.value = false
  try {
    const res = await getEditablePost(postId)
    const post = res.data
    title.value = post.content?.title ?? ''
    const rawBody = post.content?.body ?? ''
    body.value = rawBody === '.' ? '' : rawBody
    excerpt.value = post.content?.excerpt ?? null
    coverImageUrl.value = post.content?.coverImageUrl ?? null
    status.value = post.meta?.status ?? 'DRAFT'
    publicVisible.value = resolveBlogPublicVisible(post.meta)
    scopeType.value = post.scope?.organizationId ? 'ORGANIZATION' : post.scope?.teamId ? 'TEAM' : null
    const rawScopeId = post.scope?.organizationId ?? post.scope?.teamId ?? null
    scopeId.value = rawScopeId != null ? String(rawScopeId) : null
    teamSlug.value = post.scope?.teamSlug ?? null
    organizationSlug.value = post.scope?.organizationSlug ?? null
    const authorId = post.scope?.authorId
    const currentUserId = authStore.currentUser?.id
    isAuthor.value = typeof authorId === 'number' && authorId > 0 && authorId === currentUserId
    // 匿名の FOLLOWERS_ONLY は PRIVATE に倒し、保存で書き込む（AC-47）
    // 名義は edit-source に含まれない。個人記事は作者向け API から取る。取れなければ不明（null）= FOLLOWERS_ONLY を出さない安全側
    let postIdentity: string | null = null
    if (!isTeamOrOrgScope.value) {
      try {
        postIdentity = (await getMyPostIdentity(postId)).data?.identity ?? null
      }
      catch (e) {
        console.error('[blog] 記事の名義の取得に失敗しました:', e)
      }
    }
    visibilityDraft.load({
      isPersonal: !isTeamOrOrgScope.value,
      identity: postIdentity,
      visibility: post.meta?.visibility ?? 'PRIVATE',
    })
    savedVisibility.value = visibilityDraft.visibility.value
    rejectionReason.value = (post as unknown as Record<string, unknown>).rejectionReason as string | null ?? null
    savedContent.value = contentOf(title.value, body.value)
    editVersion.adopt(res)
    editVersion.clearConflict()
    autoSaveRejected.value = false
    saveFailure.value = null
  } catch (err) {
    console.error('[blog] 記事読み込みに失敗しました:', err)
    loadError.value = true
    showError($t('blog.post.loadFailed'))
  } finally {
    loading.value = false
  }
}

/** 競合中は公開系の操作を止める（他で更新された記事を、古い内容のまま公開してしまわないため）。 */
function blockedByConflict(): boolean {
  if (!conflict.value) return false
  showError($t('blog.post.versionConflict'))
  return true
}

/**
 * 「最新の内容を読み込み直す」: 入力中の内容が消えるので、確認してから読み込む。
 * 読込は editVersion の直列化の外にあるので、通信中は行わない（発行の応答と重なると、1 度しか返らないリンクを
 * 受け取れず、偽の競合も出るため。CMP-261230-1201）。ボタンも通信中は無効だが、無効化が描画される前の押下をここで止める。
 * confirm は同期で、開いている間に他の通信は始まらないため、確認の後の再検査は要らない。
 */
async function reloadLatest() {
  if (editBusy.value) return
  if (!confirm($t('blog.post.versionConflictReloadConfirm'))) return
  await load()
}

/**
 * 公開・公開申請の前の保存。未保存の公開範囲が残らなくなるまで保存し直す（合流した保存の成功では確定しないため）。
 * 保存に失敗したら false（呼び出し元は公開・申請しない）。
 */
async function saveAll(): Promise<boolean> {
  for (let i = 0; i < 3; i++) {
    if (!(await save())) return false
    if (!visibilityDraft.dirty.value) return true
  }
  return !visibilityDraft.dirty.value
}

async function save(): Promise<boolean> {
  if (loading.value || loadError.value) return false
  // ログアウト・失効後に離脱を取り消して残った画面。送っても 401 になるので送らず、復旧の手順を知らせる
  if (!authStore.currentUser) {
    showError($t('blog.post.sessionEnded'))
    return false
  }
  if (!title.value.trim()) return false
  saving.value = true
  try {
    // 公開範囲は「実際に送信する時点」の値を送り、その版までしか保存済みにしない。
    // 待機中の保存に合流した場合は自分のボディは送られない（sent は undefined）ので、未保存のまま残して saveAll が送り直す
    let sent: ReturnType<typeof visibilityDraft.beginSave> | undefined
    let sentContent: ReturnType<typeof contentOf> | undefined
    const result = await editVersion.save(postId, () => {
      sent = visibilityDraft.beginSave()
      sentContent = contentOf(title.value, body.value)
      return {
        title: title.value,
        body: body.value || '.',
        excerpt: excerpt.value,
        coverImageUrl: coverImageUrl.value,
        ...sent.body,
      }
    })
    if (result === 'ok') {
      if (sent) visibilityDraft.commit(sent)
      if (sent?.body.visibility !== undefined) savedVisibility.value = sent.body.visibility
      if (sentContent) savedContent.value = sentContent
      saveFailure.value = null
      success($t('blog_pages.edit.saved'))
    } else if (result === 'error') {
      reportSaveFailure('save')
    }
    return result === 'ok'
  } finally {
    saving.value = false
  }
}

// 今すぐ公開 / 予約公開
async function publish() {
  if (publishing.value) return
  if (blockedByConflict()) return
  // 競合・保存失敗のまま公開すると、保存されていない内容で公開してしまう
  // 押下の最初から全工程（事前保存を含む）の間は処理中にし、連打で二重に送らない
  publishing.value = true
  try {
    if (!(await saveAll())) return
    // status は BE 側 @NotBlank。ボディ無しで呼ぶと 400 になる。
    // 予約公開は BE 未実装のため即時公開のみ（UI からも導線を外している）。
    await editVersion.patch(() => publishMyPost(postId, buildBlogPublishBody(null, (d) => buildOffsetDateTimeStr(d))))
    status.value = 'PUBLISHED'

    // お知らせウィジェットに表示する場合、公開後に登録
    if (displayInAnnouncement.value && isTeamOrOrgScope.value && scopeId.value) {
      const { createAnnouncement } = useAnnouncementFeed(
        scopeType.value as 'TEAM' | 'ORGANIZATION',
        scopeId.value,
      )
      announcing.value = true
      try {
        await createAnnouncement({
          sourceType: 'BLOG_POST',
          sourceId: postId,
        }).catch(() => {
          showError($t('blog_pages.edit.announcement_failed'))
        })
      } finally {
        announcing.value = false
      }
    }
    success($t('blog_pages.edit.published'))
    await navigateTo(publishRedirectPath())
  } catch {
    showError($t('blog_pages.edit.publish_failed'))
  } finally {
    publishing.value = false
  }
}

// 再公開（CMP-261202-1047）: 非公開（UNPUBLISHED）の記事を、保存してから即時に公開へ戻す。
// 公開日時は BE が元の値を保つ（予約再公開は不可なので publishedAt は送らない）。お知らせは再登録しない
// （元の登録が公開状態に連動して再び出る）。
async function republish() {
  if (publishing.value) return
  if (blockedByConflict()) return
  // 押下の最初から全工程（事前保存を含む）の間は処理中にし、連打で二重に送らない
  publishing.value = true
  try {
    if (!(await saveAll())) return
    await editVersion.patch(() => publishMyPost(postId, { status: 'PUBLISHED' }))
    status.value = 'PUBLISHED'
    success($t('blog.post.republishSuccess'))
    await navigateTo(publishRedirectPath())
  } catch {
    showError($t('blog.post.publishStatusFailed'))
  } finally {
    publishing.value = false
  }
}

// セルフレビュー: 公開申請
async function selfReviewPublish() {
  if (selfReviewing.value) return
  if (blockedByConflict()) return
  // 未保存の公開範囲の変更を取りこぼさない: 公開申請の前に保存し、失敗したら申請しない
  // 押下の最初から全工程（事前保存を含む）の間は処理中にし、連打で二重に送らない
  selfReviewing.value = true
  try {
    if (!(await saveAll())) return
    await editVersion.patch(() => selfReviewPost(postId, { action: 'PUBLISH' }))
    status.value = 'PENDING_REVIEW'
    success($t('blog_pages.edit.submitted'))
  } catch {
    showError($t('blog_pages.edit.submit_failed'))
  } finally {
    selfReviewing.value = false
  }
}

// セルフレビュー: 下書きに戻す
async function selfReviewDraft() {
  selfReviewing.value = true
  try {
    await editVersion.patch(() => selfReviewPost(postId, { action: 'DRAFT' }))
    status.value = 'DRAFT'
    success($t('blog_pages.edit.reverted'))
  } catch {
    showError($t('blog_pages.edit.operation_failed'))
  } finally {
    selfReviewing.value = false
  }
}

// セルフレビュー: 削除
async function selfReviewDelete() {
  if (!confirm($t('blog_pages.edit.delete_confirm'))) return
  selfReviewing.value = true
  try {
    await editVersion.patch(() => selfReviewPost(postId, { action: 'DELETE' }))
    success($t('blog_pages.edit.deleted'))
    deleted.value = true
    await navigateTo(publishRedirectPath())
  } catch {
    showError($t('blog.post.deleteFailed'))
  } finally {
    selfReviewing.value = false
  }
}

// Ctrl+S で保存
function onKeydown(e: KeyboardEvent) {
  if ((e.ctrlKey || e.metaKey) && e.key === 's') {
    e.preventDefault()
    save()
  }
}

// ステータス表示用
const statusLabel = computed(() => {
  switch (status.value) {
    case 'PUBLISHED': return $t('blog.post.status.published')
    case 'SCHEDULED': return $t('blog.post.status.scheduled')
    case 'PENDING_SELF_REVIEW': return $t('blog.post.status.pendingSelfReview')
    case 'PENDING_REVIEW': return $t('blog.post.status.pendingReview')
    case 'REJECTED': return $t('blog.post.status.rejected')
    case 'ARCHIVED': return $t('blog.post.status.archived')
    case 'UNPUBLISHED': return $t('blog.post.status.unpublished')
    default: return $t('blog.post.status.draft')
  }
})

const statusSeverity = computed(() => {
  switch (status.value) {
    case 'PUBLISHED': return 'success'
    case 'SCHEDULED': return 'info'
    case 'PENDING_SELF_REVIEW': return 'warn'
    case 'PENDING_REVIEW': return 'warn'
    case 'REJECTED': return 'danger'
    case 'ARCHIVED': return 'secondary'
    case 'UNPUBLISHED': return 'warn'
    default: return 'secondary'
  }
})

// Z-C1: 運営アカウント（SYSTEM_ADMIN）向けの管理者レビューパネルは撤去した。
// BE は運営アカウントを通さない（Z-A PR3 以降）ので押しても失敗する死に導線であり、
// テナントの記事審査は運営の仕事ではない。
onMounted(async () => {
  await load()
  if (disposed || loadError.value) return
  if (typeof localStorage !== 'undefined') {
    const stored = localStorage.getItem(AUTO_SAVE_STORAGE_KEY)
    if (stored !== null) autoSaveEnabled.value = stored !== 'false'
  }
  autoSaveTimer = setInterval(runAutoSave, AUTO_SAVE_INTERVAL_MS)
})

onUnmounted(() => {
  disposed = true
  if (autoSaveTimer !== null) clearInterval(autoSaveTimer)
})
</script>

<template>
  <div class="flex h-full flex-col" @keydown="onKeydown">
    <!-- ヘッダー -->
    <div class="mb-3 flex items-center justify-between gap-3">
      <div class="flex items-center gap-2">
        <Button icon="pi pi-arrow-left" text rounded @click="router.back()" />
        <span class="text-base font-semibold text-surface-600">{{ $t('blog_pages.edit.title') }}</span>
        <Tag
          v-if="!loading && !loadError"
          :value="statusLabel"
          :severity="statusSeverity"
          rounded
        />
      </div>
      <div v-if="!loading && !loadError" class="flex items-center gap-2">
        <span class="hidden text-xs text-surface-400 lg:block">{{ $t('blog_pages.edit.save_shortcut') }}</span>
        <Button
          :label="$t('blog.duplicate.button')"
          icon="pi pi-copy"
          outlined
          severity="secondary"
          size="small"
          :loading="duplicatingId === postId"
          data-testid="blog-duplicate-button"
          @click="duplicate(postId)"
        />
        <Button
          :label="$t('button.save')"
          icon="pi pi-save"
          outlined
          size="small"
          :loading="saving"
          @click="save"
        />
        <!-- 通常の公開ボタン: DRAFT または REJECTED 時に表示 -->
        <Button
          v-if="status === 'DRAFT' || status === 'REJECTED'"
          :label="$t('blog_pages.edit.publish_now')"
          icon="pi pi-send"
          size="small"
          :loading="publishing"
          :disabled="publishing"
          data-testid="blog-publish-now-button"
          @click="publish"
        />
        <!-- 再公開ボタン: 非公開（UNPUBLISHED）時に表示（CMP-261202-1047） -->
        <Button
          v-if="status === 'UNPUBLISHED'"
          :label="$t('blog.post.republishButton')"
          icon="pi pi-replay"
          size="small"
          :loading="publishing"
          :disabled="publishing"
          data-testid="blog-republish-button"
          @click="republish"
        />
      </div>
    </div>

    <PageLoading v-if="loading" />

    <Message
      v-else-if="loadError"
      data-testid="blog-load-error"
      severity="error"
      :closable="false"
    >
      {{ $t('blog.post.loadFailed') }}
    </Message>

    <div v-else class="flex flex-col gap-4">
      <!-- 競合（他で更新済み）: 再読込は自動ではせず、入力中の内容を残したままユーザー操作に委ねる -->
      <Message v-if="conflict" data-testid="blog-version-conflict" severity="warn" :closable="false">
        <div class="flex flex-col gap-2">
          <span>{{ $t('blog.post.versionConflict') }}</span>
          <Button
            :label="$t('blog.post.versionConflictReload')"
            icon="pi pi-refresh"
            size="small"
            outlined
            class="self-start"
            :disabled="editBusy"
            @click="reloadLatest"
          />
        </div>
      </Message>

      <!-- 保存・自動保存の失敗（CMP-261208-0559）: 次の成功まで出し続ける。入力中の内容は画面に残っている -->
      <Message
        v-if="saveFailureMessageKey"
        data-testid="blog-save-failed"
        severity="error"
        :closable="false"
      >
        {{ $t(saveFailureMessageKey) }}
      </Message>

      <!-- 却下理由表示 (REJECTED ステータス時) -->
      <div v-if="status === 'REJECTED' && rejectionReason" class="rounded-lg border border-red-200 bg-red-50 p-4">
        <p class="mb-1 font-semibold text-red-700">{{ $t('blog_pages.edit.rejection_reason') }}</p>
        <p class="text-sm text-red-600">{{ rejectionReason }}</p>
      </div>

      <!--
        予約公開の導線は撤去している。
        BE に予約公開を実現する仕組み（publishedAt での公開判定・時刻到来を拾うバッチ）が無く、
        publish() は呼んだ瞬間に status を PUBLISHED にする。公開一覧のクエリも
        status = PUBLISHED のみで publishedAt を見ないため、未来日時を指定しても即時公開になる。
        「予約したのに即座に全体公開された」という事故を防ぐため、BE 実装が入るまで出さない。
      -->
      <Message
        v-if="status === 'DRAFT' || status === 'REJECTED'"
        severity="info"
        :closable="false"
      >
        {{ $t('blog.post.scheduledPublishUnavailable') }}
      </Message>

      <!-- セルフレビューセクション (PENDING_SELF_REVIEW 時) -->
      <div v-if="status === 'PENDING_SELF_REVIEW' && canSelfReview" data-testid="blog-self-review" class="rounded-lg border border-yellow-200 bg-yellow-50 p-4">
        <p class="mb-1 font-semibold text-yellow-800">■ {{ $t('blog.post.selfReview') }}</p>
        <p class="mb-3 text-sm text-yellow-700">{{ $t('blog_pages.edit.self_review_note') }}</p>
        <div class="flex flex-wrap gap-2">
          <Button
            :label="$t('blog_pages.edit.submit')"
            icon="pi pi-check"
            size="small"
            severity="success"
            :loading="selfReviewing"
            :disabled="selfReviewing"
            @click="selfReviewPublish"
          />
          <Button
            :label="$t('blog_pages.edit.to_draft')"
            icon="pi pi-undo"
            size="small"
            severity="secondary"
            outlined
            :loading="selfReviewing"
            @click="selfReviewDraft"
          />
          <Button
            :label="$t('blog_pages.edit.delete')"
            icon="pi pi-trash"
            size="small"
            severity="danger"
            outlined
            :loading="selfReviewing"
            @click="selfReviewDelete"
          />
        </div>
      </div>

      <!-- タイトル入力 -->
      <InputText
        v-model="title"
        :placeholder="$t('blog_pages.edit.title_placeholder')"
        class="w-full border-0 border-b-2 border-surface-200 bg-transparent px-1 py-2 text-2xl font-bold shadow-none outline-none focus:border-primary focus:ring-0"
        :unstyled="true"
        style="box-shadow: none"
      />

      <!-- 自動保存トグル -->
      <div class="flex items-center gap-2 text-sm text-gray-500">
        <input
          id="autosave-toggle"
          v-model="autoSaveEnabled"
          type="checkbox"
          class="h-4 w-4 cursor-pointer rounded disabled:cursor-not-allowed disabled:opacity-50"
          :disabled="autoSaveSuspended"
          :aria-describedby="autoSaveSuspended ? 'autosave-suspended' : undefined"
          @change="onAutoSaveToggle"
        >
        <label for="autosave-toggle" class="cursor-pointer select-none">
          {{ $t('blog.autoSave.label') }}
        </label>
        <span v-if="lastAutoSavedAt && !autoSaveSuspended" class="text-xs text-gray-400">
          {{ $t('blog.autoSave.lastSaved', { time: formatTime(lastAutoSavedAt) }) }}
        </span>
        <span
          v-if="autoSaveSuspended"
          id="autosave-suspended"
          data-testid="blog-autosave-suspended"
          class="text-xs text-gray-500"
        >{{ $t(autoSaveSuspendedMessageKey) }}</span>
        <Button
          v-if="autoSaveRejected && !isBlogAutoSaveSuspendedStatus(status)"
          data-testid="blog-autosave-reload"
          :label="$t('blog.post.versionConflictReload')"
          icon="pi pi-refresh"
          size="small"
          text
          :disabled="editBusy"
          @click="reloadLatest"
        />
      </div>

      <!-- メディアアップロード（画像・動画挿入） -->
      <BlogMediaUploader
        v-if="scopeType && scopeId"
        :scope-type="scopeType"
        :scope-id="scopeId"
        :blog-post-id="postId"
        @inserted="onMediaInserted"
        @uploading-change="mediaUploading = $event"
      />

      <!-- Markdownエディタ（ツールバー + 編集/プレビュー） -->
      <MarkdownEditor v-model="body" />

      <!-- プレビュー用リンク（下書き（DRAFT）と審査待ち（PENDING_REVIEW）のときだけ。外部レビュワーに下書きを見せる） -->
      <BlogPreviewLinkPanel
        :status="status"
        :submit-issue="() => editVersion.patch(() => createPreviewToken(postId))"
        :submit-revoke="() => editVersion.patch(() => deletePreviewToken(postId))"
      />

      <!-- 公開範囲（個人ブログのみ。FOLLOWERS_ONLY は実名のときだけ。CMP-261008-1704） -->
      <BlogVisibilitySelect
        :model-value="visibilityDraft.visibility.value"
        :is-personal="!isTeamOrOrgScope"
        :identity="visibilityDraft.identity.value"
        :downgraded="visibilityDraft.downgraded.value"
        :busy="visibilityBusy"
        @update:model-value="visibilityDraft.change"
      />

      <div class="rounded-lg border border-surface-200 p-3 dark:border-surface-700">
        <p class="mb-2 text-sm font-medium">
          {{ $t('public.admin.publicVisible.toggleAriaLabel') }}
        </p>
        <PublicVisibleToggle
          v-if="canTogglePublicVisible"
          v-model:public-visible="publicVisible"
          :post-id="postId"
          :submit="(value: boolean) => editVersion.patch(() => patchPublicVisible(postId, value))"
          @error="showError"
        />
        <p v-else class="text-sm text-surface-500" data-testid="blog-public-visible-author-only">
          {{ $t('public.admin.publicVisible.authorOnlyNotice') }}
        </p>
      </div>

      <!-- お知らせウィジェット表示フラグ（チーム/組織スコープのみ） -->
      <div v-if="isTeamOrOrgScope" class="rounded-lg border border-surface-200 p-3 dark:border-surface-700">
        <AnnouncementToggle v-model="displayInAnnouncement" />
        <p class="ml-6 mt-1 text-xs text-surface-400">
          {{ $t('blog_pages.edit.announcement_note') }}
        </p>
      </div>
    </div>
  </div>
</template>
