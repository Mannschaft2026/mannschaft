package com.mannschaft.app.survey;

/**
 * 匿名アンケートの結果を伏せている理由（CMP-261231-0026）。
 * 結果を見る権限がある閲覧者にだけ知らせ、権限が無い者には返さない。
 */
public enum ResultsWithheldReason {

    /** 締切前。1人答えるたびの結果の変化から誰の回答か推定できるため伏せる。 */
    BEFORE_CLOSE,

    /** 締切後だが回答者が5人未満。 */
    FEW_RESPONDENTS
}
