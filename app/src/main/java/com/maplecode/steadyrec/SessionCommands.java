package com.maplecode.steadyrec;

/** Scope stop requests to the recording for which the UI action was created. */
final class SessionCommands {
    private SessionCommands() {}
    static boolean targets(long current, long requested) { return current != 0L && requested == current; }
}
