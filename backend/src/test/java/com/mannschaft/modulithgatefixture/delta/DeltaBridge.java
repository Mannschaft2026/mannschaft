package com.mannschaft.modulithgatefixture.delta;

/** 登録済みmoduleの境界判定用の独立検体。 */
@com.mannschaft.app.common.annotation.TransitionalBridge(reason = "検体の互換橋", removalLane = "試練")
public record DeltaBridge(com.mannschaft.modulithgatefixture.epsilon.internal.Epsilon dependency) { }
