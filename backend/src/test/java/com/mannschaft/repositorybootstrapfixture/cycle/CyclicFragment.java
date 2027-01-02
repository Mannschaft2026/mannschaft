package com.mannschaft.repositorybootstrapfixture.cycle;

/** 実装が Service を介して Repository 自身へ戻る、循環参照の検体。 */
public interface CyclicFragment {

    String describe();
}
