package com.mannschaft.app.school.service;

import org.hibernate.exception.ConstraintViolationException;

import java.sql.SQLException;
import java.util.regex.Pattern;

/** 日次・時限点呼の初回保存で生じる対象限定の一意制約競合を判定する。 */
final class SchoolAttendanceSaveConflictMapper {

    private SchoolAttendanceSaveConflictMapper() {
    }

    static boolean isUniqueConstraintViolation(Throwable failure, String expectedConstraint) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                String name = violation.getConstraintName();
                if (name != null) {
                    return expectedConstraint.equals(name.substring(name.lastIndexOf('.') + 1));
                }
            }
            if (cause instanceof SQLException sqlException
                    && "23000".equals(sqlException.getSQLState())
                    && sqlException.getErrorCode() == 1062
                    && messageNamesConstraint(sqlException.getMessage(), expectedConstraint)) {
                return true;
            }
        }
        return false;
    }

    private static boolean messageNamesConstraint(String message, String constraintName) {
        if (message == null) {
            return false;
        }
        Pattern mysqlKey = Pattern.compile("(?s).*for key '(?:[^']*\\.)?"
                + Pattern.quote(constraintName) + "'.*");
        return mysqlKey.matcher(message).matches();
    }
}
