<script setup lang="ts">
// 旧 URL を価格改定一覧へ引き継ぐ。認証・認可と機能スコープ判定は遷移前に実行される。
definePageMeta({ middleware: ['auth', 'system-admin'] })

// 認証・運営権限の判定はクライアント側で行われるため、SSR では転送しない。
if (import.meta.client) {
  await navigateTo('/system-admin/price-revisions', { replace: true })
}
</script>

<template>
  <div />
</template>
