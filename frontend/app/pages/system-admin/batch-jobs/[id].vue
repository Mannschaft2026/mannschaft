<script setup lang="ts">
/**
 * 旧バッチ画面 URL（/system-admin/batch-jobs/<ID>）の互換転送（CMP-261202-1953）。
 *
 * 過去に配信済みの BATCH_FAILED 通知は actionUrl が旧 URL `/system-admin/batch-jobs[/<ログID>]` のまま残っており、
 * FE に該当ページが無く 404 になっていた。通知は新規発行分から `/system-admin/batches?job=<名前>` を指すが、
 * 既存通知のために実在する画面 /system-admin/batches へ replace 転送する（履歴を汚さない）。
 * ログ ID からバッチ名を引く API は無い（batch-logs は一覧のみ）ため、?job= は付けず一覧へ送る。
 */
definePageMeta({ middleware: ['auth', 'system-admin'] })

await navigateTo('/system-admin/batches', { replace: true })
</script>

<template>
  <div />
</template>
