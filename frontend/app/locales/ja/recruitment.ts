export default {
  "recruitment": {
    "waiver": {
      "cutoff": "集計基準時刻",
      "resultAtTime": "免除を確定した時点の結果",
      "invalid": "入力内容を確認してください。",
      "unauthenticated": "ログインし直してください。",
      "forbidden": "この操作を行う権限がありません。",
      "notFound": "対象が見つかりません。",
      "failed": "処理できませんでした。しばらくしてから再試行してください。",

      "teamRecord": "チームの記録",
      "orgRecord": "組織の記録",
      "scopeType": "対象種別",
      "scopeId": "対象ID",
      "audit": "監査詳細",
      "actor": "操作した人",
      "target": "対象者",
      "actualLift": "解除",
      "qualifying": "免除による解除",
      "repeat": "反復通知",
      "prior": "過去の回数",
      "penalty": "ペナルティ",
      "setting": "設定",
      "applied": "適用先",
      "trigger": "発動元",
      "threshold": "しきい値",
      "days": "集計日数",

      "title": "欠席記録の免除",
      "intro": "選択したこのチームまたは組織の欠席記録をペナルティ計算から除外します。欠席の事実や異議の裁定は変わりません。",
      "empty": "免除できる欠席記録はありません",
      "selected": "{count}件を選択",
      "preview": "結果を確認",
      "reason": "免除理由",
      "reasonHelp": "前後の空白を除いて150〜4096文字で入力してください。",
      "confirm": "選択した記録を免除",
      "lifted": "選択した欠席記録を免除し、ペナルティを解除しました。",
      "continues": "選択した欠席記録を免除しました。ペナルティは継続します。",
      "remaining": "選択した欠席記録を免除し、対象ペナルティを解除しました。ほかの制限は残っています。",
      "stale": "状況が変わりました。候補を更新し、もう一度結果を確認してください。",
      "rateLimit": "同じ管理者による解除は24時間以内に再実行できません。変更は保存されていません。",
      "reasonErased": "チームまたは組織が削除されたため、理由は表示できません。",
      "dateUnavailable": "日時を利用できません",
      "loadError": "読み込めませんでした。再試行してください。",
      "retry": "再試行",
      "recordId": "欠席記録 #{id}",
      "previewLifted": "選択した記録を免除すると、ペナルティは解除される見込みです。",
      "previewContinues": "選択した記録を免除しても、ペナルティは継続する見込みです。",
      "previewRemaining": "対象ペナルティは解除され、ほかの制限は残る見込みです。"
    },
    "category": {
      "futsal_open": "フットサル個人参加",
      "soccer_open": "サッカー個人参加",
      "basketball_open": "バスケットボール個人参加",
      "yoga_class": "ヨガクラス",
      "swimming_class": "スイミングクラス",
      "dance_class": "ダンスクラス",
      "fitness_class": "フィットネス・トレーニング",
      "match_opponent": "対戦相手募集",
      "practice_match": "練習試合相手募集",
      "tournament": "大会・トーナメント",
      "referee": "審判募集",
      "staff": "スタッフ・コーチ募集",
      "event_meeting": "イベント・交流会",
      "workshop": "ワークショップ・体験会",
      "other": "その他"
    },
    "status": {
      "draft": "下書き",
      "open": "募集中",
      "full": "満員",
      "closed": "締切後",
      "cancelled": "キャンセル",
      "auto_cancelled": "自動キャンセル",
      "completed": "募集成立"
    },
    "participantStatus": {
      "applied": "申込済み",
      "confirmed": "確定",
      "waitlisted": "キャンセル待ち",
      "cancelled": "キャンセル",
      "attended": "出席"
    },
    "participationType": {
      "individual": "個人参加",
      "team": "チーム参加"
    },
    "visibility": {
      "public": "全体公開",
      "scopeOnly": "スコープ内のみ",
      "supportersOnly": "サポーターのみ"
    },
    "field": {
      "title": "タイトル",
      "description": "詳細説明",
      "category": "カテゴリ",
      "subcategory": "サブカテゴリ",
      "startAt": "開催開始",
      "endAt": "開催終了",
      "applicationDeadline": "応募締切",
      "autoCancelAt": "自動キャンセル判定時刻",
      "capacity": "定員",
      "minCapacity": "最小定員",
      "location": "開催場所",
      "price": "料金",
      "paymentEnabled": "決済を有効化",
      "payeeKind": "受領者種別",
      "payeeKindUser": "個人（ユーザー）",
      "payeeKindTeam": "チーム",
      "payeeKindOrg": "組織",
      "payeeUser": "受領者",
      "payeeUserPlaceholder": "受領者を選択",
      "cancellationPolicy": "キャンセルポリシー",
      "imageUrl": "画像URL",
      "note": "メモ",
      "participationType": "参加形式",
      "visibility": "公開範囲"
    },
    "action": {
      "create": "作成",
      "publish": "公開",
      "edit": "編集",
      "save": "保存",
      "cancel": "キャンセル",
      "archive": "削除",
      "apply": "申込",
      "cancelMyApplication": "申込をキャンセル",
      "joinWaitlist": "キャンセル待ちに登録",
      "viewDetails": "詳細を見る",
      "confirmApplication": "成立させる",
      "cancelListing": "募集を取り下げる",
      "cancelledListing": "募集を取り下げました",
      "createPolicy": "ポリシー作成"
    },
    "confirmModal": {
      "cancellationFee": {
        "title": "キャンセル料の確認",
        "message": "このキャンセルにはキャンセル料が発生します。よろしいですか?",
        "feeAmountLabel": "キャンセル料",
        "freeMessage": "現在は無料でキャンセルできます。",
        "agreeButton": "同意してキャンセル",
        "disagreeButton": "戻る"
      },
      "publish": {
        "title": "募集を公開",
        "message": "この募集を公開しますか?公開後は配信スコープに通知されます。"
      },
      "cancel": {
        "title": "募集をキャンセル",
        "message": "この募集をキャンセルしますか?参加者全員に通知されます。"
      }
    },
    "management": {
      "manage": "募集管理",
      "templates": "募集テンプレート",
      "policies": "キャンセルポリシー",
      "newTemplate": "テンプレートを作成",
      "noTemplates": "募集テンプレートがありません",
      "noPolicies": "管理用のキャンセルポリシーがありません",
      "unnamedPolicy": "無題のポリシー",
      "policyInUse": "このポリシーは参照中のため変更できません。テンプレートからの参照は、テンプレート管理で別のポリシーへ切り替えるか解除できます。",
      "archivePolicy": "このキャンセルポリシーをアーカイブしますか？",
      "archiveTemplate": "この募集テンプレートをアーカイブしますか？",
      "saved": "保存しました",
      "archived": "アーカイブしました",
      "policyName": "ポリシー名",
      "invalidTiers": "段階の時間は無料境界より小さく、上から順に小さい値を指定してください。料率は1〜100%です。",
      "templateName": "テンプレート名",
      "duration": "開催時間（分）",
      "deadline": "開始の何時間前に申込を締め切るか",
      "autoCancel": "申込締切の何時間前に自動キャンセルするか",
      "keepPolicy": "現在のポリシーを保持",
      "noPolicy": "ポリシーなし",
      "invalidPolicy": "テンプレート管理で有効なキャンセルポリシーに変更するか、参照を解除してください。",
      "createFromTemplate": "テンプレートから作成",
      "createManually": "手入力で作成",
      "draftCreated": "募集の下書きを作成しました",
      "templateUnavailable": "このテンプレートは利用できません。別のテンプレートを選んでください。",
      "missingLocation": "テンプレート管理で開催場所を設定してください。",
      "saveTargets": "配信先を保存",
      "targetsSaved": "配信先を保存しました",
      "removeIncompatibleTargets": "今の公開範囲では使えない配信先を外してください。",
      "visibilityFriendTeams": "フレンドチームのみ",
      "visibilitySelectedScopes": "選択したスコープ",
      "visibilityCustom": "カスタム公開範囲",
      "visibilityUnknown": "未設定",
      "pastCutoff": "申込締切または自動キャンセル日時が過去です。日時を確認してください。"
    },
    "policy": {
      "freeUntilHoursBefore": "無料境界 (開催の何時間前まで無料か)",
      "freeUntilHoursBeforeHelp": "例: 168 = 7日前まで無料",
      "addTier": "段階を追加",
      "removeTier": "段階を削除",
      "tierOrder": "段階",
      "noPolicyMessage": "ポリシーが設定されていません"
    },
    "tier": {
      "percentage": "割合 (%)",
      "fixed": "固定金額 (円)",
      "appliesAtOrBeforeHours": "適用境界 (開催のN時間前以内)",
      "feeValue": "料金値",
      "feeType": "料金タイプ"
    },
    "nav": {
      "recruitmentListings": "募集一覧",
      "myRecruitmentListings": "自分の参加",
      "createListing": "募集を作成",
      "cancellationPolicies": "キャンセルポリシー"
    },
    "label": {
      "participants": "参加者",
      "remainingCapacity": "残り枠",
      "waitlistCount": "キャンセル待ち",
      "noListings": "募集はありません",
      "noParticipants": "参加者はいません",
      "myApplication": "あなたの申込",
      "freeOfCharge": "無料",
      "feedDescription": "フォロー先・サポーター先チームの新着募集を表示します",
      "noFeedItems": "新着募集はありません",
      "listing": "募集",
      "waitlistPosition": "キャンセル待ち #{n}位",
      "postedAt": "投稿日",
      "loadError": "データの取得に失敗しました",
      "listingLabel": "募集 #{id}"
    },
    "guide": {
      "feed": {
        "title": "新着募集の使い方",
        "what": {
          "title": "新着募集とは",
          "body": "フォロー中・サポーター先のチームが公開した新着募集が、新しい順に並ぶ閲覧専用のフィードです。気になる募集をここから見つけられます。"
        },
        "apply": {
          "title": "募集を見る・申し込む",
          "body": "カードをタップすると募集の詳細ページが開きます。申込やキャンセル待ちの登録は、その詳細ページから行います。"
        },
        "read": {
          "title": "表示の見方",
          "body": "「募集中」「満員」などのタグで受付状況がわかります。人数は「確定人数 / 定員」、料金は「¥」で表示されます。"
        }
      },
      "listings": {
        "title": "参加予定の使い方",
        "what": {
          "title": "参加予定とは",
          "body": "あなたが申込中・確定している募集がここに並びます。キャンセル済みなど終了した参加は表示されず、アクティブな参加だけが対象です。"
        },
        "status": {
          "title": "ステータスの見方",
          "body": "「確定」「申込済み」「キャンセル待ち」などのタグで現在の状態がわかります。キャンセル待ちのときは「#順位」であなたの待ち位置が表示されます。"
        },
        "detail": {
          "title": "詳細・キャンセル",
          "body": "「詳細を見る」から募集ページを開けます。申込のキャンセルなどの操作は、その詳細ページから行います。"
        }
      }
    },
    "detail": {
      "participationError": {
        "title": "参加状況を読み込めませんでした",
        "message": "申込済みかどうか確認できないため、申込と取消の操作を止めています。再読み込みしてください。"
      },
      "manageAccessError": {
        "title": "募集を管理できるか確認できませんでした",
        "message": "管理の権限を確認できないため、取り下げと参加者管理を止めています。再読み込みしてください。"
      },
      "backToList": "募集一覧へ戻る",
      "notFound": {
        "title": "募集が見つかりません",
        "message": "削除された、公開されていない、またはURLが間違っている可能性があります。"
      }
    },
    "page": {
      "myRecruitmentListings": "自分の参加予定",
      "teamRecruitmentListings": "募集枠管理",
      "newListing": "募集枠を作成",
      "editListing": "募集枠を編集",
      "listingDetail": "募集詳細",
      "cancellationPolicies": "キャンセルポリシー管理",
      "myFeed": "新着募集フィード"
    },
    "distribution": {
      "title": "配信対象",
      "members": "メンバー",
      "membersDesc": "スコープ内のメンバー全員に通知",
      "supporters": "サポーター",
      "supportersDesc": "サポーター申請が承認されたユーザーに通知",
      "followers": "フォロワー",
      "followersDesc": "フォロワーのユーザーに通知",
      "publicFeed": "パブリックフィード",
      "publicFeedDesc": "全体公開フィードに掲載",
      "warnPublicNeedsFeed": "公開範囲が「全体公開」の場合は「パブリックフィード」を含める必要があります",
      "warnSupportersOnlyNeedsSupporter": "公開範囲が「サポーターのみ」の場合は「サポーター」を含める必要があります"
    },
    "widget": {
      "feedTitle": "新着募集",
      "feedEmpty": "新着募集はありません",
      "myRecruitmentsTitle": "参加予定",
      "myRecruitmentsEmpty": "参加予定の募集はありません",
      "viewAll": "すべて表示"
    },
    "search": {
      "pageTitle": "募集を探す",
      "keyword": "キーワード",
      "keywordPlaceholder": "タイトル・説明で検索",
      "location": "開催場所",
      "locationPlaceholder": "場所で絞り込み",
      "participationType": "参加形式",
      "allTypes": "すべての形式",
      "startFrom": "開催日（From）",
      "startTo": "開催日（To）",
      "searchButton": "検索",
      "resetButton": "リセット",
      "allCategories": "すべてのカテゴリ",
      "noResults": "条件に合う募集が見つかりませんでした",
      "loadError": "募集の取得に失敗しました",
      "resultsCount": "{count}件の募集",
      "capacity": "定員",
      "remaining": "残り{count}枠",
      "free": "無料",
      "priceLabel": "{price}円",
      "applying": "申込中",
      "individual": "個人",
      "team": "チーム"
    },
    "validation": {
      "eventTimeRange": "開催終了は開催開始より後に指定してください",
      "applicationDeadline": "応募締切は開催開始より前に指定してください",
      "autoCancelAt": "自動キャンセル判定は応募締切以前に指定してください",
      "capacity": "最小定員は定員以下に指定してください"
    },
    "payee": {
      "required": "受領者種別を選択してください",
      "userRequired": "受領者ユーザーを選択してください",
      "PAYMENT_C011": "受領主体（payeeKind）が指定されていません",
      "PAYMENT_C012": "受領者ユーザーが指定されていません",
      "PAYMENT_C013": "指定された受領者はこのスコープの所属メンバーではありません"
    },
    "error": {
      "RECRUITMENT_001": "募集が見つかりません",
      "RECRUITMENT_002": "募集の作成権限がありません",
      "RECRUITMENT_005": "定員に達しています",
      "RECRUITMENT_007": "参加形式が一致しません",
      "RECRUITMENT_008": "最小定員が定員を超えています",
      "RECRUITMENT_009": "予約ラインまたは募集と時間が衝突します",
      "RECRUITMENT_012": "カテゴリが指定されていません",
      "RECRUITMENT_015": "決済を有効化する場合は料金の指定が必要です",
      "RECRUITMENT_020": "下書き募集の閲覧権限がありません",
      "RECRUITMENT_100": "不正な状態遷移です",
      "RECRUITMENT_101": "応募締切を過ぎています",
      "RECRUITMENT_102": "既にキャンセル済みです",
      "RECRUITMENT_103": "下書きのままでは申込できません",
      "RECRUITMENT_104": "開催完了済みの編集はできません",
      "RECRUITMENT_105": "既に申込済みです",
      "RECRUITMENT_106": "キャンセル待ち上限に達しています",
      "RECRUITMENT_204": "配信対象が0件のため公開できません",
      "RECRUITMENT_205": "画像URLが許可リストに含まれていません",
      "RECRUITMENT_206": "定員を確定参加者数より少なく変更できません",
      "RECRUITMENT_207": "公開範囲と配信対象の組合せが不正です",
      "RECRUITMENT_216": "開催終了は開催開始より後に指定してください",
      "RECRUITMENT_217": "応募締切は開催開始より前に指定してください",
      "RECRUITMENT_218": "自動キャンセル判定は応募締切以前に指定してください",
      "RECRUITMENT_301": "キャンセル料の決済に失敗しました",
      "RECRUITMENT_302": "キャンセルポリシーの設定が不正です",
      "RECRUITMENT_303": "キャンセルポリシーの段階が4を超えています",
      "RECRUITMENT_304": "キャンセル料の確認が必要です",
      "RECRUITMENT_307": "キャンセルポリシー段階の時間範囲が重複しています",
      "RECRUITMENT_308": "表示されたキャンセル料と実際の料金が異なります。再試算してください",
      "RECRUITMENT_305": "異議申立の期限を過ぎています",
      "RECRUITMENT_309": "NO_SHOW記録が見つかりません",
      "RECRUITMENT_310": "ペナルティが見つかりません",
      "RECRUITMENT_311": "既に異議申立済みです",
      "RECRUITMENT_312": "ペナルティ設定が見つかりません"
    },
    "noShow": {
      "pageTitle": "NO_SHOW履歴",
      "adminPageTitle": "NO_SHOW管理",
      "empty": "無断欠席の記録はありません",
      "status": {
        "pending": "確認待ち",
        "confirmed": "確定",
        "expired": "異議申立期限切れ",
        "disputed": "異議申立中",
        "revoked": "取消",
        "upheld": "確定維持"
      },
      "reason": {
        "adminMarked": "管理者記録",
        "autoDetected": "自動検出"
      },
      "disputeButton": "異議を申し立てる",
      "disputeDialog": {
        "title": "異議申立",
        "reasonLabel": "申立理由",
        "reasonPlaceholder": "具体的な理由を入力してください",
        "submit": "申立"
      },
      "resolveDialog": {
        "title": "異議解決",
        "revoke": "取消（REVOKED）",
        "uphold": "確定維持（UPHELD）",
        "adminNote": "管理者メモ",
        "submit": "解決"
      }
    },
    "penalty": {
      "pageTitle": "ペナルティ設定",
      "penaltiesPageTitle": "ペナルティ一覧",
      "emptyPenalties": "ペナルティを受けているメンバーはいません",
      "notConfigured": "ペナルティ設定はまだ行われていません（初期値を表示しています。保存すると設定が登録され、有効・無効は「有効」スイッチの状態に従います）",
      "enabled": "有効",
      "disabled": "無効",
      "thresholdCount": "閾値件数（N回）",
      "thresholdPeriodDays": "集計期間（日）",
      "penaltyDurationDays": "ペナルティ期間（日）",
      "autoDetection": "自動検出",
      "disputeAllowedDays": "異議申立期限（日）",
      "liftButton": "ペナルティ解除",
      "saveButton": "設定を保存",
      "liftDialog": {
        "title": "ペナルティ解除",
        "adminManual": "管理者手動解除"
      },
      "status": {
        "active": "有効中",
        "expired": "期限切れ",
        "lifted": "解除済み"
      }
    },
    "cancellationFeeWaive": {
      "pageTitle": "キャンセル料の免除",
      "pageDescription": "受け取るべきキャンセル料の免除",
      "unknownUser": "不明なユーザー",
      "loadMore": "もっと見る",
      "reasonTooLong": "免除理由は{max}文字以内で入力してください",
      "columns": {
        "listing": "募集",
        "user": "対象ユーザー",
        "feeAmount": "キャンセル料",
        "status": "状態",
        "cancelledAt": "キャンセル日時"
      },
      "status": {
        "pending": "未払い",
        "failed": "決済失敗",
        "uncollectible": "回収不能",
        "paid": "支払済み",
        "waived": "免除済み",
        "notRequired": "対象外"
      },
      "waiveButton": "免除する",
      "reasonLabel": "免除理由",
      "reasonPlaceholder": "免除する理由を入力してください（必須）",
      "reasonRequired": "免除理由は必須です",
      "confirmDialog": {
        "title": "キャンセル料の免除",
        "message": "キャンセル料 {amount} 円の請求を取り消します。この操作は取り消せません。\nこのユーザーに他の未払いのキャンセル料が残っている場合、募集への申込制限は解除されません。",
        "confirmButton": "免除する",
        "cancelButton": "戻る"
      },
      "emptyMessage": "免除可能なキャンセル料の記録はありません",
      "loadError": "一覧の取得に失敗しました",
      "waiveSuccess": "キャンセル料を免除しました",
      "waiveError": "免除に失敗しました"
    }
  }
}
