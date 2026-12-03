# CMP-260905-0515 独立探索の観測

以下は実際の独立探索の記録です。

```json
{
  "schemaVersion": 1,
  "runId": "cmp-260905-0515-alicization-20261203",
  "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
  "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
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
      "artifactId": "resident-a/03-attended.png",
      "sha256": "c6c454aefafbfff0e486a31609273a6677ad238eb541360f67113d69a552c3a0",
      "visibility": "private-original-not-published"
    },
    {
      "artifactId": "resident-a/05-detail.png",
      "sha256": "de70f6143964e7d61161b61e044555f2880b05026ad53e32ed772920befefc1d",
      "visibility": "private-original-not-published"
    },
    {
      "artifactId": "resident-b/start.png",
      "sha256": "08658819b87f8bedc92dafdd52bddcc4d0b6d8647ef3e4a757b238380fab3e88",
      "visibility": "private-original-not-published"
    },
    {
      "artifactId": "resident-c/start.png",
      "sha256": "9b17a2bd1627efc6b4e6b4bfabbed346982fbf12a0f14b4177a6326f90d25ecc",
      "visibility": "private-original-not-published"
    }
  ],
  "personas": [
    {
      "id": "ALIC-CMP2609050515-A-20261203",
      "personaArchetype": "組織管理者×初回導線",
      "registrationSource": "アリシゼーションテスト",
      "originalContextId": "resident-a",
      "runId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609050515-B-20261203",
      "personaArchetype": "スマホ片手操作×小さい画面",
      "registrationSource": "アリシゼーションテスト",
      "originalContextId": "resident-b",
      "runId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609050515-C-20261203",
      "personaArchetype": "途中離席×中断復帰",
      "registrationSource": "アリシゼーションテスト",
      "originalContextId": "resident-c",
      "runId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    }
  ],
  "journeys": [
    {
      "id": "ALIC-CMP2609050515-A-20261203-J1",
      "personaId": "ALIC-CMP2609050515-A-20261203",
      "purpose": "組織の予定を見つけ、出席を回答し、結果を読み返す。",
      "executionCompleted": true,
      "allGoalsReached": true,
      "goalScope": "固定製品の通常UIでの個人要対応と出欠の探索。",
      "observedOutcome": "今やることから出席を回答。ナビのカレンダーに移動し、予定詳細で自分の出席を確認。ダッシュボード内のカレンダー予定を直接選択する試みは非表示要素でタイムアウト。",
      "originalContextId": "resident-a",
      "runId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609050515-B-20261203-J1",
      "personaId": "ALIC-CMP2609050515-B-20261203",
      "purpose": "チームの予定に出席を回答し、再訪時に回答を確認する。",
      "executionCompleted": true,
      "allGoalsReached": false,
      "goalScope": "固定製品の通常UIでの個人要対応と出欠の探索。",
      "observedOutcome": "390×844で出席を回答。再ログイン後も今やることは0件。カレンダーの同じ予定は通常のタップで開けず、回答内容の読み返しは未達。",
      "originalContextId": "resident-b",
      "runId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609050515-C-20261203-J1",
      "personaId": "ALIC-CMP2609050515-C-20261203",
      "purpose": "出欠を求められた予定を探し、中断後に戻って回答を確定する。",
      "executionCompleted": true,
      "allGoalsReached": true,
      "goalScope": "固定製品の通常UIでの個人要対応と出欠の探索。",
      "observedOutcome": "モーダルをキャンセルしてカレンダーに移動。戻ると未回答が残っており、回答を完了すると現在の要対応から消えた。",
      "originalContextId": "resident-c",
      "runId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    }
  ],
  "insights": [
    {
      "id": "ALIC-CMP2609050515-B-20261203-I001",
      "featureKey": "village-events-calendar-view",
      "featureDetail": "出欠回答後の確認",
      "personaId": "ALIC-CMP2609050515-B-20261203",
      "journeyId": "ALIC-CMP2609050515-B-20261203-J1",
      "personaArchetype": "スマホ片手操作×小さい画面",
      "originalRunId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "sourceEvidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "originalObservationId": "mobile-calendar-item",
      "title": "390px幅で回答済み予定の詳細を開けなかった",
      "detail": "ダッシュボード上の出欠回答と再ログイン後の未対応0件は成功。カレンダーで予定と一致するDOMテキストはあったが、通常のタップに至らなかった。画面上の正規の代替経路と再現性は未確認。",
      "page": "/calendar",
      "urgency": "when-free",
      "priority": "could",
      "registrationSource": "アリシゼーションテスト",
      "trusted": false,
      "status": "observed-unverified",
      "coveragePassed": false
    },
    {
      "id": "ALIC-CMP2609050515-C-20261203-I001",
      "featureKey": "dashboard",
      "featureDetail": "出欠回答後の確認",
      "personaId": "ALIC-CMP2609050515-C-20261203",
      "journeyId": "ALIC-CMP2609050515-C-20261203-J1",
      "personaArchetype": "途中離席×中断復帰",
      "originalRunId": "cmp-260905-0515-alicization-20261203",
      "sourceHead": "d0fdbc68ff4f2d9e485e246c4f901962e0937c1d",
      "evidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "sourceEvidencePath": "docs/evidence/CMP-260905-0515/resident-observations-20261203.json",
      "originalObservationId": "attendance-request-notice",
      "title": "出席を回答した後も依頼のお知らせが残った",
      "detail": "住民BとCが観測した。今やることの対象は回答後に消えた。通知と現在の要対応は別のデータ経路で、通知文言に起因する混乱の程度と仕様上の修正要否は未確認。",
      "page": "/dashboard",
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
