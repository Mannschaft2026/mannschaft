package com.mannschaft.app.common;

import com.mannschaft.app.common.security.CapabilityUrlPaths;

/** Redacts capability tokens from URL paths before diagnostic data is retained. */
public final class CapabilityPathRedactor {

    private CapabilityPathRedactor() {}

    public static String redact(String rawPath) {
        return CapabilityUrlPaths.redact(rawPath);
    }
}
