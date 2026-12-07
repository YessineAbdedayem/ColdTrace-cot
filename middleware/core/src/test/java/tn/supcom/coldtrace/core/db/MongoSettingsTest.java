package tn.supcom.coldtrace.core.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoSettingsTest {

    @Test
    void theDatabaseComesFromTheUriPath() {
        MongoSettings s = MongoSettings.of("mongodb://app:secret-pass@mongo:27017/coldtrace_ml?authSource=admin");
        assertEquals("coldtrace_ml", s.database());
        assertEquals("app", s.connection().getUsername());
    }

    @Test
    void withoutUriALocalServerAndTheDefaultDatabase() {
        assertEquals("coldtrace", MongoSettings.of(null).database());
        assertEquals("coldtrace", MongoSettings.of("  ").database());
        assertEquals("coldtrace", MongoSettings.of("mongodb://mongo:27017").database());
    }

    @Test
    void theLogLineNeverShowsThePassword() {
        String line = MongoSettings.of("mongodb://app:secret-pass@mongo:27017/coldtrace").describe();
        assertFalse(line.contains("secret-pass"));
        assertTrue(line.contains("user 'app'"));
        assertTrue(MongoSettings.of(null).describe().contains("no authentication"));
    }
}
