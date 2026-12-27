package io.mzinga.plugin.kestra;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Zip files, with limits: a small one can hold a very large file. */
final class Zips {
    static final int MAX_FILES = 1000;

    interface Source {
        InputStream open(String uri) throws IOException;
    }

    interface Target {
        /** @param left the most bytes that may still come */
        void add(String name, InputStream content, long left) throws IOException;
    }

    record Entry(String name, String uri) {}

    private Zips() {}

    static void write(List<Entry> files, Source source, OutputStream out, long maxSize) throws IOException {
        if (files.isEmpty()) {
            throw new IllegalArgumentException("There are no files for the zip file.");
        }
        need(files.size());
        Set<String> taken = FileNames.none();
        long left = maxSize;
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (Entry file : files) {
                zip.putNextEntry(new ZipEntry(FileNames.unique(path(file.name()), taken)));
                try (InputStream content = source.open(file.uri())) {
                    left -= Streams.copy(content, zip, left, maxSize, "The content of the zip file");
                }
                zip.closeEntry();
            }
        }
    }

    /** @return the number of files */
    static int read(InputStream in, Target target, long maxSize) throws IOException {
        int count = 0;
        long[] left = {maxSize};
        try (ZipInputStream zip = new ZipInputStream(in)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                if (entry.isDirectory()) {
                    continue;
                }
                need(++count);
                InputStream content = new InputStream() {
                    @Override
                    public int read() throws IOException {
                        int b = zip.read();
                        left[0] -= b < 0 ? 0 : 1;
                        return b;
                    }

                    @Override
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = zip.read(b, off, len);
                        left[0] -= Math.max(n, 0);
                        return n;
                    }
                };
                target.add(path(entry.getName()), content, left[0]);
            }
        }
        if (count == 0) {
            throw new IllegalStateException("This isn't a zip file, or it is empty.");
        }
        return count;
    }

    private static void need(int count) {
        if (count > MAX_FILES) {
            throw new IllegalStateException("A zip file can have at most " + MAX_FILES + " files here.");
        }
    }

    /** Keeps folders, but nothing that leaves the archive. */
    static String path(String name) {
        StringBuilder path = new StringBuilder();
        for (String part : name.split("[/\\\\]+")) {
            if (!part.isBlank() && !part.matches("\\.+")) {
                path.append(path.isEmpty() ? "" : "/").append(FileNames.safe(part, "file"));
            }
        }
        return path.isEmpty() ? "file" : path.toString();
    }
}
