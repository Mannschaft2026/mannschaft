package com.mannschaft.app.social;

import org.springframework.transaction.annotation.Transactional;

/** 試験メソッドと共に自動ロールバックするフレンド申請fixture。 */
@Transactional
abstract class FriendRequestContractFixture extends FriendRequestDatabaseFixture {
}
