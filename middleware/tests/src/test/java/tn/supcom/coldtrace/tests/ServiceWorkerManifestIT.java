package tn.supcom.coldtrace.tests;

import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tn.supcom.coldtrace.tests.support.Env;
import tn.supcom.coldtrace.tests.support.Jsons;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The static, deterministic part of the former sw.test.cjs: the web manifest's PWA identity and the
 * icon files themselves. This needs no browser or running stack, so it is a plain unit check. The
 * service worker's runtime behaviour (registration, caching, offline shell, no API interception) is
 * covered behaviourally in the browser suite ({@link PwaBrowserIT}).
 */
@Tag("hosting")
class ServiceWorkerManifestIT {

    private final Path frontRoot = Env.repoRoot().resolve("frontends/front-office");

    @Test
    void manifestHasStandaloneIdentityAndValidOriginalPngIcons() throws Exception {
        JsonObject manifest = Jsons.object(Files.readString(frontRoot.resolve("manifest.webmanifest")));
        assertEquals("ColdTrace Front Office", manifest.getString("name"));
        assertEquals("/", manifest.getString("start_url"));
        assertEquals("/", manifest.getString("scope"));
        assertEquals("standalone", manifest.getString("display"));
        assertEquals("any", manifest.getString("orientation"));

        JsonArray icons = manifest.getJsonArray("icons");
        assertTrue(icons.stream().anyMatch(i -> "maskable".equals(i.asJsonObject().getString("purpose"))),
                "a maskable icon is declared");
        for (int i = 0; i < icons.size(); i++) {
            JsonObject icon = icons.getJsonObject(i);
            String src = icon.getString("src");
            byte[] png = Files.readAllBytes(frontRoot.resolve(src.startsWith("/") ? src.substring(1) : src));
            assertEquals("89504e470d0a1a0a", hex(png, 0, 8), "PNG signature of " + src);
            int width = beInt(png, 16);
            int height = beInt(png, 20);
            assertEquals(icon.getString("sizes"), width + "x" + height, "declared size of " + src);
        }
    }

    private static String hex(byte[] b, int from, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < from + len; i++) {
            sb.append(String.format("%02x", b[i]));
        }
        return sb.toString();
    }

    private static int beInt(byte[] b, int offset) {
        return ((b[offset] & 0xff) << 24) | ((b[offset + 1] & 0xff) << 16)
                | ((b[offset + 2] & 0xff) << 8) | (b[offset + 3] & 0xff);
    }
}
