package com.mannschaft.app.support.test;

import com.mysql.cj.BindValue;
import com.mysql.cj.MysqlType;
import com.mysql.cj.Query;
import com.mysql.cj.QueryBindings;
import com.mysql.cj.jdbc.JdbcPreparedStatement;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/** Connector/J 9.6の実呼出と同じJDBC Statementを受け、元のSQL捕捉と実bind型を両立する。 */
class BoundSqlCaptureTest {
    @Test
    void JDBC_statementが渡されたとき実bind型を捕捉する() {
        JdbcPreparedStatement statement = mock(JdbcPreparedStatement.class);
        QueryBindings bindings = mock(QueryBindings.class);
        BindValue id = mock(BindValue.class);
        BindValue type = mock(BindValue.class);
        given(statement.getQueryBindings()).willReturn(bindings);
        given(bindings.getBindValues()).willReturn(new BindValue[] {id, type});
        given(id.getMysqlType()).willReturn(MysqlType.BIGINT);
        given(type.getMysqlType()).willReturn(MysqlType.VARCHAR);
        try (var window = BoundSqlCapture.open()) {
            new BoundSqlCapture().preProcess(() -> "select * from follows where follower_id=1", statement);
            assertThat(window.statements()).containsExactly("select * from follows where follower_id=1");
            assertThat(window.boundStatements().getFirst().parameterTypes()).containsExactly("BIGINT", "VARCHAR");
            assertThat(window.boundStatements().getFirst().queryClass()).isEqualTo(statement.getClass().getName());
        }
    }

    @Test
    void 型の取得不能を未知として残し既存SQL捕捉を壊さない() {
        try (var window = BoundSqlCapture.open()) {
            new BoundSqlCapture().preProcess(() -> "select 1", mock(Query.class));
            assertThat(window.statements()).containsExactly("select 1");
            assertThat(window.boundStatements().getFirst().parameterTypes()).containsExactly("UNKNOWN");
        }
    }
}
