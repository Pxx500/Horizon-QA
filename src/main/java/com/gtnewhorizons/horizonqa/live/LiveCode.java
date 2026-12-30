package com.gtnewhorizons.horizonqa.live;

/** Protocol v1 command outcomes. A completed run carries its own test exit code. */
public enum LiveCode {

    OK(false),
    INVALID_REQUEST(false),
    UNSUPPORTED_COMMAND(false),
    INVALID_STATE(false),
    BUSY(false),
    NO_TESTS_MATCHED(false),
    DISCOVERY_FAILED(false),
    AGENT_NOT_ATTACHED(true),
    TRANSFORMED_CLASS_BLOCKED(true),
    CLASS_NOT_LOADED(true),
    REDEFINE_FAILED(true),
    STRUCTURE_CHANGE_UNSUPPORTED(true),
    RUN_INTERRUPTED(false),
    INTERNAL_ERROR(false);

    private final boolean restartRequired;

    LiveCode(boolean restartRequired) {
        this.restartRequired = restartRequired;
    }

    public boolean restartRequired() {
        return restartRequired;
    }
}
