package com.maplecode.steadyrec;

import java.nio.ByteBuffer;

/** Fail closed when Android cannot identify exactly one package for a playback UID. */
final class AppAudioRules {
    private AppAudioRules() {}

    static boolean uniqueTarget(String chosen, int uid, int ownUid, String sharedUserId, String[] packages) {
        return chosen != null && !chosen.isEmpty() && uid >= 0 && uid != ownUid && sharedUserId == null
                && packages != null && packages.length == 1 && chosen.equals(packages[0]);
    }

    static boolean hasSignal(ByteBuffer pcm, int bytes) {
        for (int i = 0; i < bytes - 1; i += 2) {
            if (pcm.getShort(i) != 0) return true;
        }
        return false;
    }
}
