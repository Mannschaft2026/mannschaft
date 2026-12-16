package com.mannschaft.app.shift.service;

import java.sql.SQLException;

/** 親行を解放してから操作を再試行すべき、未終端予約または親ロックの競合。 */
final class ShiftPublicationReservationBusyException extends RuntimeException {

    /** MySQL ER_LOCK_NOWAIT。ほかの永続化障害は競合扱いして隠さない。 */
    private static final int MYSQL_LOCK_NOWAIT = 3572;

    ShiftPublicationReservationBusyException() {
        super("シフトの公開変更と予算操作が競合しています");
    }

    ShiftPublicationReservationBusyException(RuntimeException cause) {
        super("シフトの公開変更と予算操作が競合しています", cause);
    }

    static boolean causedByNoWait(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getErrorCode() == MYSQL_LOCK_NOWAIT) {
                return true;
            }
        }
        return false;
    }
}
