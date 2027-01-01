export default {
  "recruitment": {
    "waiver": {
      "cutoff": "计算基准时间",
      "resultAtTime": "确认免除时的结果",
      "invalid": "请检查输入内容。",
      "unauthenticated": "请重新登录。",
      "forbidden": "您没有执行此操作的权限。",
      "notFound": "未找到对应内容。",
      "failed": "无法完成操作，请稍后重试。",

      "teamRecord": "团队记录",
      "orgRecord": "组织记录",
      "scopeType": "类型",
      "scopeId": "编号",
      "audit": "审计详情",
      "actor": "操作者",
      "target": "对象",
      "actualLift": "已解除",
      "qualifying": "符合条件的解除",
      "repeat": "重复提醒",
      "prior": "之前次数",
      "penalty": "处罚",
      "setting": "设置",
      "applied": "适用范围",
      "trigger": "触发来源",
      "threshold": "阈值",
      "days": "统计天数",

      "title": "免除缺席记录",
      "intro": "将此团队或组织中选定的缺席记录排除在处罚计算之外。缺席事实和异议裁定不变。",
      "empty": "没有可免除的缺席记录",
      "selected": "已选择 {count} 条",
      "preview": "预览结果",
      "reason": "免除原因",
      "reasonHelp": "去除首尾空白后请输入150至4096个字符。",
      "confirm": "免除所选记录",
      "lifted": "已免除所选缺席记录并解除处罚。",
      "continues": "已免除所选缺席记录，处罚仍然有效。",
      "remaining": "已免除所选缺席记录并解除相关处罚，其他限制仍然有效。",
      "stale": "情况已变更。请刷新记录并重新预览结果。",
      "rateLimit": "同一管理员不能在24小时内再次为此人解除处罚。更改未保存。",
      "reasonErased": "由于团队或组织已删除，无法显示原因。",
      "dateUnavailable": "日期不可用",
      "loadError": "无法加载。请重试。",
      "retry": "重试",
      "recordId": "缺席记录 #{id}",
      "previewLifted": "免除所选记录后，预计处罚将被解除。",
      "previewContinues": "免除所选记录后，预计处罚仍将继续。",
      "previewRemaining": "预计相关处罚将被解除，但其他限制仍将继续。"
    },
    "category": {
      "futsal_open": "五人制足球个人参加",
      "soccer_open": "足球个人参加",
      "basketball_open": "篮球个人参加",
      "yoga_class": "瑜伽课",
      "swimming_class": "游泳课",
      "dance_class": "舞蹈课",
      "fitness_class": "健身训练",
      "match_opponent": "招募对战对手",
      "practice_match": "招募练习赛对手",
      "tournament": "比赛・锦标赛",
      "referee": "招募裁判",
      "staff": "招募工作人员・教练",
      "event_meeting": "活动・交流会",
      "workshop": "工作坊・体验会",
      "other": "其他"
    },
    "status": {
      "draft": "草稿",
      "open": "招募中",
      "full": "已满",
      "closed": "已截止",
      "cancelled": "已取消",
      "auto_cancelled": "已自动取消",
      "completed": "招募成立"
    },
    "participantStatus": {
      "applied": "已申请",
      "confirmed": "已确认",
      "waitlisted": "候补中",
      "cancelled": "已取消",
      "attended": "已出席"
    },
    "participationType": {
      "individual": "个人参加",
      "team": "团队参加"
    },
    "visibility": {
      "public": "公开",
      "scopeOnly": "仅范围内",
      "supportersOnly": "仅支持者"
    },
    "field": {
      "title": "标题",
      "description": "详细说明",
      "category": "类别",
      "subcategory": "子类别",
      "startAt": "开始时间",
      "endAt": "结束时间",
      "applicationDeadline": "申请截止时间",
      "autoCancelAt": "自动取消判定时间",
      "capacity": "名额",
      "minCapacity": "最小名额",
      "location": "举办地点",
      "price": "费用",
      "paymentEnabled": "启用支付",
      "payeeKind": "收款方类型",
      "payeeKindUser": "个人（用户）",
      "payeeKindTeam": "团队",
      "payeeKindOrg": "组织",
      "payeeUser": "收款方",
      "payeeUserPlaceholder": "选择收款方",
      "cancellationPolicy": "取消政策",
      "imageUrl": "图片URL",
      "note": "备注",
      "participationType": "参加形式",
      "visibility": "公开范围"
    },
    "action": {
      "create": "创建",
      "publish": "发布",
      "edit": "编辑",
      "save": "保存",
      "cancel": "取消",
      "archive": "删除",
      "apply": "申请",
      "cancelMyApplication": "取消我的申请",
      "joinWaitlist": "加入候补",
      "viewDetails": "查看详情",
      "confirmApplication": "确认成立",
      "cancelListing": "撤下招募",
      "cancelledListing": "招募已撤下",
      "createPolicy": "创建政策"
    },
    "confirmModal": {
      "cancellationFee": {
        "title": "确认取消费用",
        "message": "此次取消将产生费用。确定要继续吗?",
        "feeAmountLabel": "取消费用",
        "freeMessage": "目前可以免费取消。",
        "agreeButton": "同意并取消",
        "disagreeButton": "返回"
      },
      "publish": {
        "title": "发布招募",
        "message": "要发布此招募吗?发布后将通知配送范围。"
      },
      "cancel": {
        "title": "取消招募",
        "message": "要取消此招募吗?将通知所有参加者。"
      }
    },
    "management": {
      "manage": "招募管理",
      "templates": "招募模板",
      "policies": "取消政策",
      "newTemplate": "创建模板",
      "noTemplates": "暂无招募模板",
      "noPolicies": "没有可管理的取消政策",
      "unnamedPolicy": "未命名政策",
      "policyInUse": "此政策仍有关联，无法更改。可在模板管理中更换政策或解除模板关联。",
      "archivePolicy": "要归档此取消政策吗？",
      "archiveTemplate": "要归档此招募模板吗？",
      "saved": "已保存",
      "archived": "已归档",
      "policyName": "政策名称",
      "invalidTiers": "各档小时数必须小于免费取消时限，并由上到下递减。费率必须介于 1% 和 100% 之间。",
      "templateName": "模板名称",
      "duration": "活动时长（分钟）",
      "deadline": "活动开始前多少小时截止报名",
      "autoCancel": "报名截止前多少小时自动取消",
      "keepPolicy": "保留当前政策",
      "noPolicy": "无政策",
      "invalidPolicy": "请在模板管理中选择有效的取消政策，或解除关联。",
      "createFromTemplate": "从模板创建",
      "createManually": "手动创建",
      "draftCreated": "已创建招募草稿",
      "templateUnavailable": "此模板不可用。请选择其他模板。",
      "missingLocation": "请在模板管理中设置活动地点。",
      "saveTargets": "保存分发对象",
      "targetsSaved": "已保存分发对象",
      "removeIncompatibleTargets": "请移除当前可见范围不允许的分发对象。",
      "visibilityFriendTeams": "仅好友队伍",
      "visibilitySelectedScopes": "选定范围",
      "visibilityCustom": "自定义可见范围",
      "visibilityUnknown": "未设置",
      "pastCutoff": "报名截止或自动取消时间已过。请检查日期和时间。"
    },
    "policy": {
      "freeUntilHoursBefore": "免费边界 (开始前N小时之前免费)",
      "freeUntilHoursBeforeHelp": "示例: 168 = 7天前免费",
      "addTier": "添加阶段",
      "removeTier": "删除阶段",
      "tierOrder": "阶段",
      "noPolicyMessage": "未设置政策"
    },
    "tier": {
      "percentage": "百分比 (%)",
      "fixed": "固定金额 (日元)",
      "appliesAtOrBeforeHours": "适用边界 (开始前N小时以内)",
      "feeValue": "费用值",
      "feeType": "费用类型"
    },
    "nav": {
      "recruitmentListings": "招募列表",
      "myRecruitmentListings": "我的参加",
      "createListing": "创建招募",
      "cancellationPolicies": "取消政策"
    },
    "detail": {
      "participationError": {
        "title": "无法加载您的参加状态",
        "message": "由于无法确认您是否已报名，报名和取消操作暂时不可用。请重新加载。"
      },
      "manageAccessError": {
        "title": "无法确认您是否可以管理此招募",
        "message": "由于无法确认您的管理权限，撤回招募和管理参加者的操作暂时不可用。请重新加载。"
      },
      "backToList": "返回招募列表",
      "notFound": {
        "title": "未找到该招募",
        "message": "该招募可能已被删除、尚未公开，或链接地址有误。"
      }
    },
    "page": {
      "myRecruitmentListings": "我的参加预定",
      "teamRecruitmentListings": "招募管理",
      "newListing": "创建招募",
      "editListing": "编辑招募",
      "listingDetail": "招募详情",
      "cancellationPolicies": "取消政策管理",
      "myFeed": "招募动态"
    },
    "label": {
      "participants": "参加者",
      "remainingCapacity": "剩余名额",
      "waitlistCount": "候补人数",
      "noListings": "暂无招募",
      "noParticipants": "暂无参加者",
      "myApplication": "您的申请",
      "freeOfCharge": "免费",
      "feedDescription": "关注/支持的团队的最新招募",
      "noFeedItems": "暂无最新招募",
      "listing": "招募",
      "waitlistPosition": "候补 #{n}",
      "postedAt": "发布于",
      "loadError": "数据加载失败",
      "listingLabel": "招募 #{id}"
    },
    "guide": {
      "feed": {
        "title": "新招募的使用方法",
        "what": {
          "title": "什么是新招募",
          "body": "这是一个只读动态，按时间从新到旧显示你关注或支持的团队发布的新招募，帮助你发现感兴趣的招募。"
        },
        "apply": {
          "title": "查看与报名",
          "body": "点击卡片可打开招募详情页。报名或加入候补名单请在详情页进行。"
        },
        "read": {
          "title": "如何看显示内容",
          "body": "通过\"招募中\"\"满员\"等标签可了解状态。人数显示为\"确定人数 / 名额\"，费用以\"¥\"显示。"
        }
      },
      "listings": {
        "title": "参加计划的使用方法",
        "what": {
          "title": "什么是参加计划",
          "body": "你已报名或已确定的招募会显示在这里。仅显示进行中的参加，已取消或已结束的不会显示。"
        },
        "status": {
          "title": "如何看状态",
          "body": "通过\"确定\"\"已报名\"\"候补中\"等标签了解当前状态。候补时会以\"#排名\"显示你的等候位置。"
        },
        "detail": {
          "title": "详情与取消",
          "body": "通过\"查看详情\"打开招募页面。取消报名等操作请在详情页进行。"
        }
      }
    },
    "distribution": {
      "title": "配信对象",
      "members": "成员",
      "membersDesc": "通知范围内的所有成员",
      "supporters": "支持者",
      "supportersDesc": "通知已批准的支持者",
      "followers": "关注者",
      "followersDesc": "通知关注者",
      "publicFeed": "公开动态",
      "publicFeedDesc": "发布到公开动态",
      "warnPublicNeedsFeed": "公开范围为\"全体公开\"时需要包含\"公开动态\"",
      "warnSupportersOnlyNeedsSupporter": "公开范围为\"仅支持者\"时需要包含\"支持者\""
    },
    "widget": {
      "feedTitle": "最新招募",
      "feedEmpty": "暂无最新招募",
      "myRecruitmentsTitle": "我的参加预定",
      "myRecruitmentsEmpty": "暂无参加预定",
      "viewAll": "查看全部"
    },
    "search": {
      "pageTitle": "查找招募",
      "keyword": "关键词",
      "keywordPlaceholder": "按标题或描述搜索",
      "location": "地点",
      "locationPlaceholder": "按地点筛选",
      "participationType": "参与形式",
      "allTypes": "所有形式",
      "startFrom": "开始日期（从）",
      "startTo": "开始日期（至）",
      "searchButton": "搜索",
      "resetButton": "重置",
      "allCategories": "所有类别",
      "noResults": "没有找到符合条件的招募",
      "loadError": "获取招募信息失败",
      "resultsCount": "{count}条招募",
      "capacity": "定员",
      "remaining": "剩余{count}名额",
      "free": "免费",
      "priceLabel": "¥{price}",
      "applying": "申请中",
      "individual": "个人",
      "team": "团队"
    },
    "validation": {
      "eventTimeRange": "结束时间必须晚于开始时间",
      "applicationDeadline": "报名截止时间必须早于开始时间",
      "autoCancelAt": "自动取消时间必须不晚于报名截止时间",
      "capacity": "最低人数不能超过人数上限"
    },
    "payee": {
      "required": "请选择收款方类型",
      "userRequired": "请选择收款方用户",
      "PAYMENT_C011": "未指定收款主体（payeeKind）",
      "PAYMENT_C012": "未指定收款方用户",
      "PAYMENT_C013": "指定的收款方不是此范围的成员"
    },
    "error": {
      "RECRUITMENT_001": "未找到招募",
      "RECRUITMENT_002": "没有创建招募的权限",
      "RECRUITMENT_005": "名额已满",
      "RECRUITMENT_007": "参加形式不匹配",
      "RECRUITMENT_008": "最小名额超过总名额",
      "RECRUITMENT_009": "时间与预约线或其他招募冲突",
      "RECRUITMENT_012": "未指定类别",
      "RECRUITMENT_015": "启用支付时必须指定费用",
      "RECRUITMENT_020": "没有查看草稿招募的权限",
      "RECRUITMENT_100": "状态转换不合法",
      "RECRUITMENT_101": "已超过申请截止时间",
      "RECRUITMENT_102": "已经取消",
      "RECRUITMENT_103": "草稿状态下无法申请",
      "RECRUITMENT_104": "已结束的招募无法编辑",
      "RECRUITMENT_105": "已经申请过",
      "RECRUITMENT_106": "候补名单已满",
      "RECRUITMENT_204": "配送对象为0无法发布",
      "RECRUITMENT_205": "图片URL不在白名单中",
      "RECRUITMENT_206": "无法将名额减少到低于已确认参加者数",
      "RECRUITMENT_207": "公开范围与配送对象不一致",
      "RECRUITMENT_216": "结束时间必须晚于开始时间",
      "RECRUITMENT_217": "报名截止时间必须早于开始时间",
      "RECRUITMENT_218": "自动取消时间不得晚于报名截止时间",
      "RECRUITMENT_301": "取消费用支付失败",
      "RECRUITMENT_302": "取消政策设置不正确",
      "RECRUITMENT_303": "取消政策阶段超过4个",
      "RECRUITMENT_304": "需要确认取消费用",
      "RECRUITMENT_307": "取消政策阶段时间范围重叠",
      "RECRUITMENT_308": "显示的取消费用与实际不符。请重新计算",
      "RECRUITMENT_305": "异议申请期限已过",
      "RECRUITMENT_309": "未找到NO_SHOW记录",
      "RECRUITMENT_310": "未找到处罚",
      "RECRUITMENT_311": "已提交异议",
      "RECRUITMENT_312": "未找到处罚设置"
    },
    "noShow": {
      "pageTitle": "NO_SHOW记录",
      "adminPageTitle": "NO_SHOW管理",
      "empty": "暂无缺席记录。",
      "status": {
        "pending": "待确认",
        "confirmed": "确定",
        "expired": "异议期限已过",
        "disputed": "异议中",
        "revoked": "撤销",
        "upheld": "维持"
      },
      "reason": {
        "adminMarked": "管理员记录",
        "autoDetected": "自动检测"
      },
      "disputeButton": "提出异议",
      "disputeDialog": {
        "title": "提出异议",
        "reasonLabel": "理由",
        "reasonPlaceholder": "请输入具体理由",
        "submit": "提交"
      },
      "resolveDialog": {
        "title": "解决异议",
        "revoke": "撤销（REVOKED）",
        "uphold": "维持（UPHELD）",
        "adminNote": "管理员备注",
        "submit": "解决"
      }
    },
    "penalty": {
      "pageTitle": "处罚设置",
      "penaltiesPageTitle": "处罚列表",
      "emptyPenalties": "目前没有受到处罚的成员。",
      "notConfigured": "尚未设置处罚规则。当前显示的是默认值，保存后将登记设置，是否生效取决于“启用”开关的状态。",
      "enabled": "有效",
      "disabled": "无效",
      "thresholdCount": "阈值次数",
      "thresholdPeriodDays": "统计周期（天）",
      "penaltyDurationDays": "处罚期间（天）",
      "autoDetection": "自动检测",
      "disputeAllowedDays": "异议期限（天）",
      "liftButton": "解除处罚",
      "saveButton": "保存设置",
      "liftDialog": {
        "title": "解除处罚",
        "adminManual": "管理员手动解除"
      },
      "status": {
        "active": "有效中",
        "expired": "已过期",
        "lifted": "已解除"
      }
    },
    "cancellationFeeWaive": {
      "pageTitle": "取消费减免",
      "pageDescription": "减免应由您收取的取消费",
      "unknownUser": "未知用户",
      "loadMore": "查看更多",
      "reasonTooLong": "减免理由请控制在{max}个字符以内",
      "columns": {
        "listing": "招募",
        "user": "对象用户",
        "feeAmount": "取消费",
        "status": "状态",
        "cancelledAt": "取消时间"
      },
      "status": {
        "pending": "未支付",
        "failed": "支付失败",
        "uncollectible": "无法回收",
        "paid": "已支付",
        "waived": "已减免",
        "notRequired": "不适用"
      },
      "waiveButton": "减免",
      "reasonLabel": "减免理由",
      "reasonPlaceholder": "请输入减免理由（必填）",
      "reasonRequired": "减免理由为必填项",
      "confirmDialog": {
        "title": "取消费减免",
        "message": "将取消 {amount} 日元的取消费请求。此操作无法撤销。\n如果该用户还有其他未支付的取消费，报名限制将不会解除。",
        "confirmButton": "减免",
        "cancelButton": "返回"
      },
      "emptyMessage": "没有可减免的取消费记录",
      "loadError": "获取列表失败",
      "waiveSuccess": "已减免取消费",
      "waiveError": "减免失败"
    }
  }
}
