export default {
  "recruitment": {
    "waiver": {
      "cutoff": "집계 기준 시각",
      "resultAtTime": "면제 확정 당시 결과",
      "invalid": "입력 내용을 확인하세요.",
      "unauthenticated": "다시 로그인하세요.",
      "forbidden": "이 작업을 수행할 권한이 없습니다.",
      "notFound": "대상을 찾을 수 없습니다.",
      "failed": "처리하지 못했습니다. 잠시 후 다시 시도하세요.",

      "teamRecord": "팀 기록",
      "orgRecord": "조직 기록",
      "scopeType": "유형",
      "scopeId": "ID",
      "audit": "감사 상세",
      "actor": "처리자",
      "target": "대상자",
      "actualLift": "해제",
      "qualifying": "해당 해제",
      "repeat": "반복 알림",
      "prior": "이전 횟수",
      "penalty": "제재",
      "setting": "설정",
      "applied": "적용 대상",
      "trigger": "발동 출처",
      "threshold": "기준값",
      "days": "집계 일수",

      "title": "결석 기록 면제",
      "intro": "이 팀 또는 조직에서 선택한 결석 기록을 제재 계산에서 제외합니다. 결석 사실과 이의 결정은 바뀌지 않습니다.",
      "empty": "면제할 수 있는 결석 기록이 없습니다",
      "selected": "{count}건 선택됨",
      "preview": "결과 미리 보기",
      "reason": "면제 사유",
      "reasonHelp": "앞뒤 공백을 제외하고 150~4,096자를 입력하세요.",
      "confirm": "선택한 기록 면제",
      "lifted": "선택한 결석 기록을 면제하고 제재를 해제했습니다.",
      "continues": "선택한 결석 기록을 면제했습니다. 제재는 계속됩니다.",
      "remaining": "선택한 결석 기록을 면제하고 해당 제재를 해제했습니다. 다른 제한은 남아 있습니다.",
      "stale": "상태가 변경되었습니다. 기록을 새로고침하고 결과를 다시 확인하세요.",
      "rateLimit": "같은 관리자는 24시간 이내에 이 사람의 제재를 다시 해제할 수 없습니다. 변경 사항은 저장되지 않았습니다.",
      "reasonErased": "팀 또는 조직이 삭제되어 사유를 표시할 수 없습니다.",
      "dateUnavailable": "날짜를 사용할 수 없습니다",
      "loadError": "불러오지 못했습니다. 다시 시도하세요.",
      "retry": "다시 시도",
      "recordId": "결석 기록 #{id}",
      "previewLifted": "선택한 기록을 면제하면 제재가 해제될 것으로 예상됩니다.",
      "previewContinues": "선택한 기록을 면제해도 제재가 계속될 것으로 예상됩니다.",
      "previewRemaining": "해당 제재는 해제되지만 다른 제한은 남을 것으로 예상됩니다."
    },
    "category": {
      "futsal_open": "풋살 개인 참가",
      "soccer_open": "축구 개인 참가",
      "basketball_open": "농구 개인 참가",
      "yoga_class": "요가 클래스",
      "swimming_class": "수영 클래스",
      "dance_class": "댄스 클래스",
      "fitness_class": "피트니스・트레이닝",
      "match_opponent": "대전 상대 모집",
      "practice_match": "연습 경기 상대 모집",
      "tournament": "대회・토너먼트",
      "referee": "심판 모집",
      "staff": "스태프・코치 모집",
      "event_meeting": "이벤트・교류회",
      "workshop": "워크숍・체험회",
      "other": "기타"
    },
    "status": {
      "draft": "초안",
      "open": "모집 중",
      "full": "정원 마감",
      "closed": "마감 후",
      "cancelled": "취소",
      "auto_cancelled": "자동 취소",
      "completed": "모집 성립"
    },
    "participantStatus": {
      "applied": "신청 완료",
      "confirmed": "확정",
      "waitlisted": "대기 중",
      "cancelled": "취소",
      "attended": "참석"
    },
    "participationType": {
      "individual": "개인 참가",
      "team": "팀 참가"
    },
    "visibility": {
      "public": "전체 공개",
      "scopeOnly": "범위 내만",
      "supportersOnly": "서포터만"
    },
    "field": {
      "title": "제목",
      "description": "상세 설명",
      "category": "카테고리",
      "subcategory": "서브 카테고리",
      "startAt": "개최 시작",
      "endAt": "개최 종료",
      "applicationDeadline": "신청 마감",
      "autoCancelAt": "자동 취소 판정 시각",
      "capacity": "정원",
      "minCapacity": "최소 정원",
      "location": "개최 장소",
      "price": "요금",
      "paymentEnabled": "결제 활성화",
      "payeeKind": "수령인 유형",
      "payeeKindUser": "개인（사용자）",
      "payeeKindTeam": "팀",
      "payeeKindOrg": "조직",
      "payeeUser": "수령인",
      "payeeUserPlaceholder": "수령인 선택",
      "cancellationPolicy": "취소 정책",
      "imageUrl": "이미지 URL",
      "note": "메모",
      "participationType": "참가 형식",
      "visibility": "공개 범위"
    },
    "action": {
      "create": "작성",
      "publish": "공개",
      "edit": "편집",
      "save": "저장",
      "cancel": "취소",
      "archive": "삭제",
      "apply": "신청",
      "cancelMyApplication": "내 신청 취소",
      "joinWaitlist": "대기열에 등록",
      "viewDetails": "자세히 보기",
      "confirmApplication": "확정",
      "cancelListing": "모집 내리기",
      "cancelledListing": "모집을 내렸습니다",
      "createPolicy": "정책 작성"
    },
    "confirmModal": {
      "cancellationFee": {
        "title": "취소 수수료 확인",
        "message": "이 취소에는 취소 수수료가 발생합니다. 진행하시겠습니까?",
        "feeAmountLabel": "취소 수수료",
        "freeMessage": "현재는 무료로 취소할 수 있습니다.",
        "agreeButton": "동의하고 취소",
        "disagreeButton": "돌아가기"
      },
      "publish": {
        "title": "모집 공개",
        "message": "이 모집을 공개하시겠습니까? 공개 후 배포 범위에 알림이 갑니다."
      },
      "cancel": {
        "title": "모집 취소",
        "message": "이 모집을 취소하시겠습니까? 모든 참가자에게 알림이 갑니다."
      }
    },
    "management": {
      "manage": "모집 관리",
      "templates": "모집 템플릿",
      "policies": "취소 정책",
      "newTemplate": "템플릿 만들기",
      "noTemplates": "모집 템플릿이 없습니다",
      "noPolicies": "관리할 취소 정책이 없습니다",
      "unnamedPolicy": "이름 없는 정책",
      "policyInUse": "이 정책은 연결되어 있어 변경할 수 없습니다. 템플릿 관리에서 다른 정책을 선택하거나 연결을 해제할 수 있습니다.",
      "archivePolicy": "이 취소 정책을 보관하시겠습니까?",
      "archiveTemplate": "이 모집 템플릿을 보관하시겠습니까?",
      "saved": "저장했습니다",
      "archived": "보관했습니다",
      "policyName": "정책 이름",
      "invalidTiers": "단계별 시간은 무료 취소 기준보다 작아야 하며 위에서 아래로 줄어들어야 합니다. 요율은 1~100%입니다.",
      "templateName": "템플릿 이름",
      "duration": "진행 시간(분)",
      "deadline": "시작 몇 시간 전에 신청을 마감할지",
      "autoCancel": "신청 마감 몇 시간 전에 자동 취소할지",
      "keepPolicy": "현재 정책 유지",
      "noPolicy": "정책 없음",
      "invalidPolicy": "템플릿 관리에서 활성 취소 정책을 선택하거나 연결을 해제하세요.",
      "createFromTemplate": "템플릿으로 만들기",
      "createManually": "직접 입력하여 만들기",
      "draftCreated": "모집 초안을 만들었습니다",
      "templateUnavailable": "사용할 수 없는 템플릿입니다. 다른 템플릿을 선택하세요.",
      "missingLocation": "템플릿 관리에서 장소를 설정하세요.",
      "saveTargets": "배포 대상 저장",
      "targetsSaved": "배포 대상을 저장했습니다",
      "removeIncompatibleTargets": "현재 공개 범위에서 사용할 수 없는 배포 대상을 제거하세요.",
      "visibilityFriendTeams": "친구 팀만",
      "visibilitySelectedScopes": "선택한 범위",
      "visibilityCustom": "사용자 지정 공개 범위",
      "visibilityUnknown": "설정되지 않음",
      "pastCutoff": "신청 마감 또는 자동 취소 시간이 이미 지났습니다. 날짜와 시간을 확인하세요."
    },
    "policy": {
      "freeUntilHoursBefore": "무료 경계 (개최 N시간 전까지 무료)",
      "freeUntilHoursBeforeHelp": "예: 168 = 7일 전까지 무료",
      "addTier": "단계 추가",
      "removeTier": "단계 삭제",
      "tierOrder": "단계",
      "noPolicyMessage": "정책이 설정되지 않았습니다"
    },
    "tier": {
      "percentage": "비율 (%)",
      "fixed": "고정 금액 (엔)",
      "appliesAtOrBeforeHours": "적용 경계 (개최 N시간 이내)",
      "feeValue": "수수료 값",
      "feeType": "수수료 유형"
    },
    "nav": {
      "recruitmentListings": "모집 목록",
      "myRecruitmentListings": "내 참가",
      "createListing": "모집 작성",
      "cancellationPolicies": "취소 정책"
    },
    "detail": {
      "participationError": {
        "title": "참여 상태를 불러오지 못했습니다",
        "message": "신청 여부를 확인할 수 없어 신청과 취소를 할 수 없습니다. 다시 불러와 주세요."
      },
      "manageAccessError": {
        "title": "이 모집을 관리할 수 있는지 확인하지 못했습니다",
        "message": "관리 권한을 확인할 수 없어 모집 철회와 참가자 관리를 할 수 없습니다. 다시 불러와 주세요."
      },
      "backToList": "모집 목록으로 돌아가기",
      "notFound": {
        "title": "모집을 찾을 수 없습니다",
        "message": "삭제되었거나, 공개되지 않았거나, URL이 잘못되었을 수 있습니다."
      }
    },
    "page": {
      "myRecruitmentListings": "내 참가 예정",
      "teamRecruitmentListings": "모집 관리",
      "newListing": "모집 작성",
      "editListing": "모집 편집",
      "listingDetail": "모집 상세",
      "cancellationPolicies": "취소 정책 관리",
      "myFeed": "모집 피드"
    },
    "label": {
      "participants": "참가자",
      "remainingCapacity": "남은 자리",
      "waitlistCount": "대기 인원",
      "noListings": "모집이 없습니다",
      "noParticipants": "참가자가 없습니다",
      "myApplication": "내 신청",
      "freeOfCharge": "무료",
      "feedDescription": "팔로우/서포터 팀의 새 모집",
      "noFeedItems": "새 모집이 없습니다",
      "listing": "모집",
      "waitlistPosition": "대기 #{n}번",
      "postedAt": "게시일",
      "loadError": "데이터를 불러오지 못했습니다",
      "listingLabel": "모집 #{id}"
    },
    "guide": {
      "feed": {
        "title": "새 모집 사용법",
        "what": {
          "title": "새 모집이란",
          "body": "팔로우 중이거나 서포터로 있는 팀이 공개한 새 모집이 최신순으로 표시되는 읽기 전용 피드입니다. 관심 있는 모집을 여기서 찾을 수 있습니다."
        },
        "apply": {
          "title": "모집 보기·신청",
          "body": "카드를 누르면 모집 상세 페이지가 열립니다. 신청이나 대기 등록은 상세 페이지에서 진행합니다."
        },
        "read": {
          "title": "표시 보는 법",
          "body": "\"모집 중\", \"만원\" 등의 태그로 상태를 알 수 있습니다. 인원은 \"확정 인원 / 정원\", 요금은 \"¥\"로 표시됩니다."
        }
      },
      "listings": {
        "title": "참가 예정 사용법",
        "what": {
          "title": "참가 예정이란",
          "body": "신청 중이거나 확정된 모집이 여기에 표시됩니다. 진행 중인 참가만 표시되며, 취소되거나 종료된 참가는 표시되지 않습니다."
        },
        "status": {
          "title": "상태 보는 법",
          "body": "\"확정\", \"신청 완료\", \"대기\" 등의 태그로 현재 상태를 알 수 있습니다. 대기 중일 때는 \"#순위\"로 대기 위치가 표시됩니다."
        },
        "detail": {
          "title": "상세·취소",
          "body": "\"상세 보기\"로 모집 페이지를 열 수 있습니다. 신청 취소 등의 조작은 상세 페이지에서 진행합니다."
        }
      }
    },
    "distribution": {
      "title": "배포 대상",
      "members": "멤버",
      "membersDesc": "스코프 내 모든 멤버에게 알림",
      "supporters": "서포터",
      "supportersDesc": "승인된 서포터에게 알림",
      "followers": "팔로워",
      "followersDesc": "팔로워에게 알림",
      "publicFeed": "공개 피드",
      "publicFeedDesc": "공개 피드에 게시",
      "warnPublicNeedsFeed": "공개 범위가 '전체 공개'인 경우 '공개 피드'를 포함해야 합니다",
      "warnSupportersOnlyNeedsSupporter": "공개 범위가 '서포터만'인 경우 '서포터'를 포함해야 합니다"
    },
    "widget": {
      "feedTitle": "새 모집",
      "feedEmpty": "새 모집이 없습니다",
      "myRecruitmentsTitle": "참가 예정",
      "myRecruitmentsEmpty": "참가 예정이 없습니다",
      "viewAll": "전체 보기"
    },
    "search": {
      "pageTitle": "모집 찾기",
      "keyword": "키워드",
      "keywordPlaceholder": "제목 또는 설명으로 검색",
      "location": "장소",
      "locationPlaceholder": "장소로 필터링",
      "participationType": "참가 형식",
      "allTypes": "모든 형식",
      "startFrom": "시작일 (From)",
      "startTo": "시작일 (To)",
      "searchButton": "검색",
      "resetButton": "초기화",
      "allCategories": "모든 카테고리",
      "noResults": "조건에 맞는 모집을 찾을 수 없습니다",
      "loadError": "모집 정보를 가져오지 못했습니다",
      "resultsCount": "{count}건의 모집",
      "capacity": "정원",
      "remaining": "잔여 {count}자리",
      "free": "무료",
      "priceLabel": "¥{price}",
      "applying": "신청 중",
      "individual": "개인",
      "team": "팀"
    },
    "validation": {
      "eventTimeRange": "종료 시간은 시작 시간보다 이후여야 합니다",
      "applicationDeadline": "신청 마감은 시작 시간보다 이전이어야 합니다",
      "autoCancelAt": "자동 취소 시각은 신청 마감 이전이어야 합니다",
      "capacity": "최소 정원은 정원을 초과할 수 없습니다"
    },
    "payee": {
      "required": "수령인 유형을 선택해주세요",
      "userRequired": "수령인 사용자를 선택해주세요",
      "PAYMENT_C011": "수령 주체（payeeKind）가 지정되지 않았습니다",
      "PAYMENT_C012": "수령인 사용자가 지정되지 않았습니다",
      "PAYMENT_C013": "지정된 수령인이 이 스코프의 소속 멤버가 아닙니다"
    },
    "error": {
      "RECRUITMENT_001": "모집을 찾을 수 없습니다",
      "RECRUITMENT_002": "모집 작성 권한이 없습니다",
      "RECRUITMENT_005": "정원에 도달했습니다",
      "RECRUITMENT_007": "참가 형식이 일치하지 않습니다",
      "RECRUITMENT_008": "최소 정원이 정원을 초과합니다",
      "RECRUITMENT_009": "예약 라인 또는 다른 모집과 시간이 충돌합니다",
      "RECRUITMENT_012": "카테고리가 지정되지 않았습니다",
      "RECRUITMENT_015": "결제를 활성화할 경우 요금 지정이 필요합니다",
      "RECRUITMENT_020": "초안 모집의 열람 권한이 없습니다",
      "RECRUITMENT_100": "잘못된 상태 전환입니다",
      "RECRUITMENT_101": "신청 마감을 지났습니다",
      "RECRUITMENT_102": "이미 취소되었습니다",
      "RECRUITMENT_103": "초안 상태에서는 신청할 수 없습니다",
      "RECRUITMENT_104": "종료된 모집은 편집할 수 없습니다",
      "RECRUITMENT_105": "이미 신청했습니다",
      "RECRUITMENT_106": "대기열 한도를 초과했습니다",
      "RECRUITMENT_204": "배포 대상이 0건이므로 공개할 수 없습니다",
      "RECRUITMENT_205": "이미지 URL이 화이트리스트에 없습니다",
      "RECRUITMENT_206": "정원을 확정 참가자 수보다 적게 변경할 수 없습니다",
      "RECRUITMENT_207": "공개 범위와 배포 대상이 일치하지 않습니다",
      "RECRUITMENT_216": "종료 시간은 시작 시간보다 이후여야 합니다",
      "RECRUITMENT_217": "신청 마감은 시작 시간보다 이전이어야 합니다",
      "RECRUITMENT_218": "자동 취소 시각은 신청 마감보다 늦을 수 없습니다",
      "RECRUITMENT_301": "취소 수수료 결제에 실패했습니다",
      "RECRUITMENT_302": "취소 정책 설정이 잘못되었습니다",
      "RECRUITMENT_303": "취소 정책 단계가 4개를 초과합니다",
      "RECRUITMENT_304": "취소 수수료 확인이 필요합니다",
      "RECRUITMENT_307": "취소 정책 단계의 시간 범위가 중복됩니다",
      "RECRUITMENT_308": "표시된 취소 수수료가 실제와 다릅니다. 다시 계산하세요",
      "RECRUITMENT_305": "이의 신청 기한이 지났습니다",
      "RECRUITMENT_309": "NO_SHOW 기록을 찾을 수 없습니다",
      "RECRUITMENT_310": "패널티를 찾을 수 없습니다",
      "RECRUITMENT_311": "이미 이의 신청되었습니다",
      "RECRUITMENT_312": "패널티 설정을 찾을 수 없습니다"
    },
    "noShow": {
      "pageTitle": "NO_SHOW 이력",
      "adminPageTitle": "NO_SHOW 관리",
      "empty": "무단 결석 기록이 없습니다.",
      "status": {
        "pending": "확인 대기",
        "confirmed": "확정",
        "expired": "이의 신청 기한 만료",
        "disputed": "이의 신청 중",
        "revoked": "취소",
        "upheld": "유지"
      },
      "reason": {
        "adminMarked": "관리자 기록",
        "autoDetected": "자동 감지"
      },
      "disputeButton": "이의 신청",
      "disputeDialog": {
        "title": "이의 신청",
        "reasonLabel": "사유",
        "reasonPlaceholder": "구체적인 사유를 입력하세요",
        "submit": "신청"
      },
      "resolveDialog": {
        "title": "이의 해결",
        "revoke": "취소（REVOKED）",
        "uphold": "유지（UPHELD）",
        "adminNote": "관리자 메모",
        "submit": "해결"
      }
    },
    "penalty": {
      "pageTitle": "패널티 설정",
      "penaltiesPageTitle": "패널티 목록",
      "emptyPenalties": "현재 패널티를 받고 있는 멤버가 없습니다.",
      "notConfigured": "패널티 설정이 아직 되어 있지 않습니다. 기본값을 표시하고 있으며, 저장하면 설정이 등록되고 적용 여부는 '활성화' 스위치 상태에 따릅니다.",
      "enabled": "활성",
      "disabled": "비활성",
      "thresholdCount": "임계값 횟수",
      "thresholdPeriodDays": "집계 기간（일）",
      "penaltyDurationDays": "패널티 기간（일）",
      "autoDetection": "자동 감지",
      "disputeAllowedDays": "이의 신청 기한（일）",
      "liftButton": "패널티 해제",
      "saveButton": "설정 저장",
      "liftDialog": {
        "title": "패널티 해제",
        "adminManual": "관리자 수동 해제"
      },
      "status": {
        "active": "활성 중",
        "expired": "만료",
        "lifted": "해제됨"
      }
    },
    "cancellationFeeWaive": {
      "pageTitle": "취소 수수료 면제",
      "pageDescription": "수령해야 할 취소 수수료의 면제",
      "unknownUser": "알 수 없는 사용자",
      "loadMore": "더 보기",
      "reasonTooLong": "면제 사유는 {max}자 이내로 입력해 주세요",
      "columns": {
        "listing": "모집",
        "user": "대상 사용자",
        "feeAmount": "취소 수수료",
        "status": "상태",
        "cancelledAt": "취소 일시"
      },
      "status": {
        "pending": "미납",
        "failed": "결제 실패",
        "uncollectible": "회수 불가",
        "paid": "지불 완료",
        "waived": "면제됨",
        "notRequired": "대상 아님"
      },
      "waiveButton": "면제하기",
      "reasonLabel": "면제 사유",
      "reasonPlaceholder": "면제 사유를 입력해 주세요（필수）",
      "reasonRequired": "면제 사유는 필수입니다",
      "confirmDialog": {
        "title": "취소 수수료 면제",
        "message": "취소 수수료 {amount}엔 청구를 취소합니다. 이 작업은 되돌릴 수 없습니다.\n이 사용자에게 다른 미납 취소 수수료가 남아 있는 경우, 모집 신청 제한은 해제되지 않습니다.",
        "confirmButton": "면제하기",
        "cancelButton": "돌아가기"
      },
      "emptyMessage": "면제 가능한 취소 수수료 기록이 없습니다",
      "loadError": "목록을 가져오지 못했습니다",
      "waiveSuccess": "취소 수수료를 면제했습니다",
      "waiveError": "면제에 실패했습니다"
    }
  }
}
