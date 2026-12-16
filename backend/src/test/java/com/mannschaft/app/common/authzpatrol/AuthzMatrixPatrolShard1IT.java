package com.mannschaft.app.common.authzpatrol;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.condition.EnabledIf;

/** 認可の機械巡回試験の shard 1（分類台帳の行のうち {@link PatrolShards#shardOf} が 1 のもの）。専用タスク authzPatrolTest だけが走らせる。 */
@Tag("authz-patrol")
@DisplayName("認可の機械巡回 shard 1")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class AuthzMatrixPatrolShard1IT extends AuthzMatrixPatrolBase {

    @Override
    int shard() {
        return 1;
    }
}
