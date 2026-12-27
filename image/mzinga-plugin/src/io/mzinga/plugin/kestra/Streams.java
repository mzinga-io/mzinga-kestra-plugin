package io.mzinga.plugin.kestra;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

final class Streams {
    private Streams() {}

    /** Copies at most {@code max} bytes, and fails when there are more. */
    static long copy(InputStream from, OutputStream to, long max, String what) throws IOException {
        return copy(from, to, max, max, what);
    }

    /** @param left what is left of {@code max} for this one of several */
    static long copy(InputStream from, OutputStream to, long left, long max, String what) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        long size = 0;
        for (int n; (n = from.read(buffer)) >= 0; ) {
            size += n;
            if (size > left) {
                throw new IllegalStateException(tooLarge(what, max));
            }
            to.write(buffer, 0, n);
        }
        return size;
    }

    static String tooLarge(String what, long max) {
        return what + " is larger than " + (max >= 1_000_000 ? max / 1_000_000 + " MB." : max + " bytes.");
    }
}
