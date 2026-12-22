package com.maplecode.steadyrec;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

final class RecordingCopy {
    private RecordingCopy() {}

    enum Failure { EMPTY, LENGTH_CHANGED, INCOMPLETE }

    static final class InvalidCopyException extends IOException {
        final Failure failure;
        InvalidCopyException(Failure failure) {
            super(failure.name()); // Technical reason; RecordingOutput supplies the user-facing text.
            this.failure = failure;
        }
    }

    static void transfer(InputStream input, OutputStream output, long expected) throws IOException {
        if (expected <= 0) throw new InvalidCopyException(Failure.EMPTY);
        byte[] buffer = new byte[256 * 1024];
        long written = 0;
        for (int length; (length = input.read(buffer)) != -1;) {
            if (length == 0 || length > expected - written) throw new InvalidCopyException(Failure.LENGTH_CHANGED);
            output.write(buffer, 0, length);
            written += length;
        }
        if (written != expected) throw new InvalidCopyException(Failure.INCOMPLETE);
        output.flush();
    }
}
