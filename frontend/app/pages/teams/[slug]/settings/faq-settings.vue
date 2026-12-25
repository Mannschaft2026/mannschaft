<script setup lang="ts">
/**
 * F21.1 §5.5: チーム FAQ 設定ページ。
 *
 * カテゴリ別固定 6 問 + 自由質問（最大 7 件）を編集する。
 * 認可（ADMIN）・ロード・保存・トーストは FaqSettingsEditor が担う。
 *
 * 設計書: docs/features/F21.1_geo_optimization.md §5.5.6
 */
definePageMeta({ layout: 'team', middleware: 'auth' })

const route = useRoute()
const teamSlug = String(route.params.slug)
const { state: gateState, error: gateError, load: reloadGate } = useTeamAccessGate(teamSlug)
</script>

<template>
  <div>
    <ScopeDeniedEntry v-if="gateState === 'notFound'" scope-type="TEAM" :slug="teamSlug" />
    <div v-else-if="gateState === 'loading'" class="flex justify-center py-8">
      <LoadingBounce />
    </div>
    <DashboardErrorState v-else-if="gateState === 'error'" :error="gateError" @retry="reloadGate" />
    <template v-else>
      <div class="mx-auto max-w-2xl p-4">
        <!-- ハブ（設定一覧）から入る画面。ブックマーク等で直接開いても戻れるよう固定リンクにする。 -->
        <BackButton :to="`/teams/${teamSlug}/admin/settings`" />
        <FaqSettingsEditor
          scope-type="team"
          :scope-id="teamSlug"
        />
      </div>
    </template>
  </div>
</template>
