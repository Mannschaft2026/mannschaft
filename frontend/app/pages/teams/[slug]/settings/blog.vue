<script setup lang="ts">
/**
 * チームのブログ設定（掲載申請の承認不要設定）ページ（CMP-261207-0833。F06.1 blog_scope_settings）。
 *
 * 取得・保存はスコープ管理者（ADMIN、MANAGE_CONTENT の DEPUTY_ADMIN）だけ。
 * CMP-261124-0159 PR-Z（F00 §20.5.6 系統 2）: 最初にチーム詳細を useTeamAccessGate で判定し、403/404 の間は本文（設定 API）を呼ばずに
 * 共通の「見つかりません」を出す。権限のない管理者以外の 403/404 は BlogScopeSettingsPanel が同じ「見つかりません」に置き換える。
 */
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)
</script>

<template>
  <div class="container mx-auto max-w-2xl p-4">
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <div v-else>
      <PageHeader :title="$t('blog.scopeSettings.title')" class="mb-4" />
      <BlogScopeSettingsPanel scope-type="team" :scope-id="teamSlug" />
    </div>
  </div>
</template>
