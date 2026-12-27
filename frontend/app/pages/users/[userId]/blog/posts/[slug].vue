<script setup lang="ts">
import type { BlogPostResponse, BlogSeries, BlogTag } from '~/types/cms'
import type { GateCheckResponse } from '~/types/payment'
import { parseBlogUserId } from '~/utils/blogPostReadQuery'
import { getApiErrorCode, isScopeNotFound } from '~/utils/loadError'

definePageMeta({ key: route => route.fullPath })
const { t } = useI18n()
const route = useRoute()
const userId = parseBlogUserId(route.params.userId)
const slug = route.params.slug as string
// フォロー API の followedId は number。安全に表せない巨大な ID ではボタンを出さない
const followUserId = userId !== null && Number.isSafeInteger(Number(userId)) ? Number(userId) : null

const { getUserPost, addMitayo, removeMitayo } = useBlogApi()
const { checkAccess } = useContentGateApi()
const { handleError } = useErrorHandler()

const post = ref<BlogPostResponse | null>(null)
const notFound = ref(false)
const loading = ref(true)
const mitayoLoading = ref(false)
const gateLoading = ref(false)
const gateResult = ref<GateCheckResponse | null>(null)
let postSequence = 0

async function loadPost() {
  const request = ++postSequence
  loading.value = true
  post.value = null
  notFound.value = false
  gateResult.value = null
  try {
    if (userId === null) {
      notFound.value = true
      return
    }
    const res = await getUserPost(userId, slug)
    if (request !== postSequence) return
    post.value = res.data
    // 記事取得後にペイウォール判定（POST = ブログ記事）
    if (post.value?.id) {
      await loadGateCheck(post.value.id, request)
    }
  } catch (error) {
    if (request !== postSequence) return
    if (isScopeNotFound(error)) {
      notFound.value = true
      return
    }
    handleError(error)
  } finally {
    if (request === postSequence) loading.value = false
  }
}

async function loadGateCheck(postId: number, request: number) {
  gateLoading.value = true
  try {
    const res = await checkAccess('POST', postId)
    if (request === postSequence) gateResult.value = res.data
  } catch {
    if (request !== postSequence) return
    // gate-check API 失敗時のフォールバック: BE が未課金で body をマスク(null)する仕様のため、
    // 本文の有無をアクセス可否の真実として使う（無条件 fail-open を廃止）。
    const hasBody = !!(post.value?.content?.body)
    gateResult.value = { accessible: hasBody, titleHidden: false, requiredItems: [] }
  } finally {
    if (request === postSequence) gateLoading.value = false
  }
}

async function handleToggleMitayo() {
  if (!post.value || mitayoLoading.value) return
  mitayoLoading.value = true
  try {
    const res = post.value.stats?.mitayo
      ? await removeMitayo(post.value.id)
      : await addMitayo(post.value.id)
    post.value = {
      ...post.value,
      stats: {
        ...post.value.stats,
        viewCount: post.value.stats?.viewCount ?? 0,
        readingTimeMinutes: post.value.stats?.readingTimeMinutes ?? null,
        mitayo: res.data.mitayo,
        mitayoCount: res.data.mitayoCount,
      },
    }
  } catch (error) {
    // 表示中にスコープのアーカイブ・非公開化や有料ゲートの変更で記事が読めなくなると、BE は記事の不在と同一の
    // 404 CMS_001 を返す（CMP-261125-2120）。記事を出したままトーストを重ねず、記事詳細の「見つからない」表示へ切り替える。
    if (getApiErrorCode(error) === 'CMS_001') {
      postSequence++
      post.value = null
      gateResult.value = null
      notFound.value = true
      return
    }
    handleError(error)
  } finally {
    mitayoLoading.value = false
  }
}

// CMP-261203-1523: 購入できない閲覧者への案内に添えるスコープのページ（チーム/組織記事のみ。個人記事は null）
const paywallScopeKind = computed<'TEAM' | 'ORGANIZATION' | null>(() => {
  if (post.value?.scope?.teamSlug) return 'TEAM'
  if (post.value?.scope?.organizationSlug) return 'ORGANIZATION'
  return null
})
const paywallScopeLink = computed<string | null>(() => {
  const scope = post.value?.scope
  if (scope?.teamSlug) return `/teams/${encodeURIComponent(scope.teamSlug)}`
  if (scope?.organizationSlug) return `/organizations/${encodeURIComponent(scope.organizationSlug)}`
  return null
})

// タイトル非表示（titleHidden=true）のときは OGP でも非表示にする
const effectiveTitle = computed<string>(() => {
  if (gateResult.value?.titleHidden && !gateResult.value?.accessible) {
    return t('blog_pages.detail.fallback_title')
  }
  return post.value?.content?.title ?? t('blog_pages.detail.fallback_title')
})

useHead(() => ({
  title: effectiveTitle.value,
  meta: [
    {
      name: 'description',
      content:
        gateResult.value?.titleHidden && !gateResult.value?.accessible
          ? ''
          : (post.value?.content?.excerpt ?? post.value?.content?.title ?? ''),
    },
    {
      property: 'og:title',
      content:
        gateResult.value?.titleHidden && !gateResult.value?.accessible
          ? ''
          : (post.value?.content?.title ?? ''),
    },
    {
      property: 'og:description',
      content:
        gateResult.value?.titleHidden && !gateResult.value?.accessible
          ? ''
          : (post.value?.content?.excerpt ?? ''),
    },
    ...(post.value?.content?.coverImageUrl &&
    !(gateResult.value?.titleHidden && !gateResult.value?.accessible)
      ? [{ property: 'og:image', content: post.value.content.coverImageUrl }]
      : []),
  ],
}))

const seriesForNav = computed<BlogSeries | null>(() => {
  if (!post.value?.seriesId || !post.value?.seriesName) return null
  return {
    id: post.value.seriesId,
    title: post.value.seriesName,
    description: null,
    postCount: 0,
    createdAt: '',
  }
})

const tagsForRelated = computed<BlogTag[]>(() => {
  if (!post.value?.tags) return []
  return post.value.tags.map((t) => ({ id: t.id, name: t.name, postCount: 0 }))
})

function onTagClick(tag: BlogTag) {
  navigateTo(`/users/${userId}/blog?tag=${tag.id}`)
}

onMounted(() => loadPost())
onScopeDispose(() => { ++postSequence })
</script>

<template>
  <div class="mx-auto max-w-3xl px-4 py-8">
    <div class="mb-6 flex items-center gap-3">
      <BackButton :to="`/users/${userId}/blog`" />
      <!-- CMP-261008-1704 フォロー／解除。操作後は記事を取り直す（解除するとフォロワー限定記事は閲覧できなくなる） -->
      <UserFollowButton v-if="followUserId !== null" class="ml-auto" :user-id="followUserId" @changed="loadPost" />
    </div>

    <PageLoading v-if="loading" />

    <template v-else-if="post">
      <!-- ペイウォール判定中 or ロック時: PaywallLock でコンテンツをラップ -->
      <PaywallLock
        :loading="gateLoading"
        :gate-result="gateResult"
        :scope-link="paywallScopeLink"
        :scope-kind="paywallScopeKind"
      >
        <BlogPostDetail :post="post" @tag-click="onTagClick" />

        <div class="mt-4 flex justify-center">
          <TimelineMitayoButton
            :mitayo="post.stats?.mitayo ?? false"
            :mitayo-count="post.stats?.mitayoCount ?? 0"
            :loading="mitayoLoading"
            @toggle="handleToggleMitayo"
          />
        </div>

        <BlogSeriesNav
          v-if="seriesForNav"
          :series="seriesForNav"
          :current-post-id="post.id"
          class="mt-8"
        />

        <BlogRelatedPosts
          :tags="tagsForRelated"
          :current-post-id="post.id"
          class="mt-8"
        />
      </PaywallLock>
    </template>

    <DashboardEmptyState
      v-else-if="notFound"
      icon="pi pi-book"
      :message="$t('blog.post.notFound')"
    />

    <DashboardEmptyState
      v-else
      icon="pi pi-book"
      :message="$t('blog.post.noPost')"
    />
  </div>
</template>
