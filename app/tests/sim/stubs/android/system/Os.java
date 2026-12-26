package android.system;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;

public final class Os {
    /** Set by a test: a path ending so cannot be stat'ed (too many open files). */
    public static volatile String failOn;

    public static StructStat stat(String path) throws ErrnoException {
        String bad = failOn;
        if (bad != null && path.endsWith(bad)) throw new ErrnoException("stat", OsConstants.EMFILE);
        try {
            BasicFileAttributes a = Files.readAttributes(Paths.get(path), BasicFileAttributes.class);
            return new StructStat(a.isDirectory() ? 1 : a.isRegularFile() ? 2 : 0, a.size(), a.lastModifiedTime().toMillis());
        } catch (NoSuchFileException e) {
            throw new ErrnoException("stat", OsConstants.ENOENT);
        } catch (Exception e) {
            throw new ErrnoException("stat", 5);
        }
    }
}
