package com.mannschaft.app.common.authzpatrol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIf;

/** 認可の機械巡回試験の shard 3（分類台帳の行のうち {@link PatrolShards#shardOf} が 3 のもの）。専用タスク authzPatrolTest だけが走らせる。 */
@Tag("authz-patrol")
@DisplayName("認可の機械巡回 shard 3")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class AuthzMatrixPatrolShard3IT extends AuthzMatrixPatrolBase {

    @Override
    int shard() {
        return 3;
    }
}
