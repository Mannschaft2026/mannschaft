<script setup lang="ts">
/**
 * 組織のブログ設定（掲載申請の承認不要設定）ページ（CMP-261207-0833。F06.1 blog_scope_settings）。
 *
 * 取得・保存はスコープ管理者（ADMIN、MANAGE_CONTENT の DEPUTY_ADMIN）だけ。org-role-guard（ADMIN 専用）は
 * MANAGE_CONTENT の DEPUTY_ADMIN まで拒むため使わず、権限のない者・部外者は BE の 403/404 を
 * BlogScopeSettingsPanel が共通の「見つかりません」に置き換える（URL 直打ちも同じ）。
 */
definePageMeta({ layout: 'organization', middleware: 'auth' })

const route = useRoute()
const orgSlug = computed(() => String(route.params.slug))
</script>

<template>
  <div class="container mx-auto max-w-2xl p-4">
    <PageHeader :title="$t('blog.scopeSettings.title')" class="mb-4" />
    <BlogScopeSettingsPanel scope-type="organization" :scope-id="orgSlug" />
  </div>
</template>
