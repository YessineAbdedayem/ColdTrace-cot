package tn.supcom.coldtrace.tests.support;

import java.nio.file.Files;
import java.nio.file.Path;

/** Small helpers for environment variables and for locating the repository root from the test module. */
public final class Env {

    private Env() {
    }

    public static String get(String name, String fallback) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? fallback : v;
    }

    public static String require(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalStateException("Required environment variable " + name + " is not set");
        }
        return v;
    }

    public static int getInt(String name, int fallback) {
        String v = System.getenv(name);
        return (v == null || v.isBlank()) ? fallback : Integer.parseInt(v.trim());
    }

    /** The repository root: walk up from the module until a directory with middleware/ and frontends/ is found. */
    public static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (Path p = dir; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("middleware")) && Files.isDirectory(p.resolve("frontends"))) {
                return p;
            }
        }
        // Running from middleware/tests: the root is two levels up.
        return dir.getParent() != null && dir.getParent().getParent() != null
                ? dir.getParent().getParent() : dir;
    }
}
