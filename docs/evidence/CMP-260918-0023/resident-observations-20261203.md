# CMP-260918-0023 独立探索の観測

以下は実際の独立探索の記録です。

```json
{
  "schemaVersion": 1,
  "runId": "cmp-260918-0023-alicization-20261203",
  "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
  "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
  "trusted": false,
  "status": "observed-unverified",
  "coveragePassed": false,
  "registrationSource": "actual-resident-artifacts",
  "executionCompleted": true,
  "allGoalsReached": false,
  "independentResidentCount": 3,
  "independentJourneyCount": 3,
  "artifacts": [
    {
      "artifactId": "observer-b/revisit-04.png",
      "sha256": "457fe42108341dd42baf9fbd4567159527e0ddc5a803ea1f5952fa2d5f35fb20",
      "visibility": "private-original-not-published"
    },
    {
      "artifactId": "observer-c/revisit-08.png",
      "sha256": "3eefc8227f22abcae8a068cf237d26a5c4617f4ba59ca85c7b6af82547f6de16",
      "visibility": "private-original-not-published"
    },
    {
      "artifactId": "observer-c/revisit-09.png",
      "sha256": "3eefc8227f22abcae8a068cf237d26a5c4617f4ba59ca85c7b6af82547f6de16",
      "visibility": "private-original-not-published"
    }
  ],
  "personas": [
    {
      "id": "ALIC-CMP2609180023-A-20261203",
      "personaArchetype": "組織管理者×初回導線",
      "registrationSource": "アリシゼーションテスト",
      "originalContextId": "resident-a",
      "runId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609180023-B-20261203",
      "personaArchetype": "スマホ片手操作×ナビゲーション",
      "registrationSource": "アリシゼーションテスト",
      "originalContextId": "resident-b",
      "runId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609180023-C-20261203",
      "personaArchetype": "低リテラシー×中断復帰",
      "registrationSource": "アリシゼーションテスト",
      "originalContextId": "resident-c",
      "runId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    }
  ],
  "journeys": [
    {
      "id": "ALIC-CMP2609180023-A-20261203-J1",
      "personaId": "ALIC-CMP2609180023-A-20261203",
      "purpose": "委員会一覧を見つけ、準備中と活動中を区別する。",
      "executionCompleted": true,
      "allGoalsReached": false,
      "goalScope": "固定製品・別組織・独立ブラウザでの委員会一覧の読み取り。",
      "observedOutcome": "委員会モジュール未有効の初回は未達。有効化後も管理者メニューの探索で一覧まで到達しなかった。別の制御ブラウザでは組織シェルが読み込み中で止まった。",
      "originalContextId": "resident-a",
      "runId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609180023-B-20261203-J1",
      "personaId": "ALIC-CMP2609180023-B-20261203",
      "purpose": "小さい画面で委員会を見つけ、2状態を区別する。",
      "executionCompleted": true,
      "allGoalsReached": true,
      "goalScope": "固定製品・別組織・独立ブラウザでの委員会一覧の読み取り。",
      "observedOutcome": "初回は一覧に到達せず。有効化後は390pxの組織メニューで業務・運用を展開し、委員会一覧の準備中・活動中を各1件確認。",
      "originalContextId": "resident-b",
      "runId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609180023-C-20261203-J1",
      "personaId": "ALIC-CMP2609180023-C-20261203",
      "purpose": "委員会を見つけ、2状態を区別し、別画面から戻る。",
      "executionCompleted": true,
      "allGoalsReached": true,
      "goalScope": "固定製品・別組織・独立ブラウザでの委員会一覧の読み取り。",
      "observedOutcome": "有効化後に組織メニューから両状態を確認。戻るで組織ダッシュボードに移動してから、同じメニューで一覧に戻れた。",
      "originalContextId": "resident-c",
      "runId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    }
  ],
  "insights": [
    {
      "id": "ALIC-CMP2609180023-A-20261203-I001",
      "featureKey": "organization-manage-organization-admin",
      "featureDetail": "委員会一覧への管理者導線",
      "personaId": "ALIC-CMP2609180023-A-20261203",
      "journeyId": "ALIC-CMP2609180023-A-20261203-J1",
      "personaArchetype": "組織管理者×初回導線",
      "originalRunId": "cmp-260918-0023-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "sourceEvidencePath": "docs/evidence/CMP-260918-0023/resident-observations-20261203.json",
      "originalObservationId": "resident-a-desktop-entry",
      "title": "機能有効化後もデスクトップで委員会一覧を見つけられなかった",
      "detail": "住民Aは有効な委員会設定を確認したが一覧に未到達。別の制御試験では組織シェルが読み込み中だった。BとCは通常メニューから一覧に到達したため、リンクの欠落や再現条件は未確定。",
      "page": "/organizations",
      "urgency": "when-free",
      "priority": "could",
      "registrationSource": "アリシゼーションテスト",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    }
  ]
}
```
