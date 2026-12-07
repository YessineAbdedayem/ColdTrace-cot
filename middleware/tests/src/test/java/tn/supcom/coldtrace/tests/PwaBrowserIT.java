package tn.supcom.coldtrace.tests;

import com.google.gson.JsonElement;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.WaitUntilState;
import com.sun.net.httpserver.HttpServer;
import jakarta.json.JsonArray;
import jakarta.json.JsonObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tn.supcom.coldtrace.tests.support.Env;
import tn.supcom.coldtrace.tests.support.Jsons;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real-browser PWA checks with Playwright for Java, port of pwa-browser.cjs. Chromium trusts the
 * development CA through the NSS database CI imports it into (same as before). This suite also covers
 * the service worker's runtime behaviour that sw.test.cjs used to check against a mock: registration
 * and control, a shell-only cache with no API/WebSocket data, offline shell, and an explicit update
 * that activates new assets and removes only obsolete ColdTrace caches.
 *
 * Uses the running stack's real data. With PWA_TEST_ACTIONS=1 it creates and restores one door fault.
 */
@Tag("browser")
class PwaBrowserIT {

    private final Path frontRoot = Env.repoRoot().resolve("frontends/front-office");
    private final Path output = frontRoot.resolve("test-results");
    private final String base = Env.get("FRONT_OFFICE_URL", "https://www.coldtrace.test");
    private final String api = base.replaceFirst("://www\\.", "://api.");
    private final String username = Env.require("PWA_TEST_USER");
    private final String password = Env.require("PWA_TEST_PASSWORD");

    private final List<String> errors = new ArrayList<>();
    private final List<String> workerErrors = new ArrayList<>();
    private final int[] activeSockets = {0};
    private Map<String, String> apiHeaders;

    @Test
    void pwa() throws Exception {
        Files.createDirectories(output);
        try (Playwright playwright = Playwright.create()) {
            BrowserType.LaunchOptions launch = new BrowserType.LaunchOptions().setHeadless(true);
            String exe = System.getenv("BROWSER_EXECUTABLE");
            if (exe != null && !exe.isBlank()) {
                launch.setExecutablePath(Path.of(exe));
            }
            Browser browser = playwright.chromium().launch(launch);
            String savedFaultSensor = null;
            String savedFaultValue = null;
            BrowserContext context = browser.newContext(new Browser.NewContextOptions()
                    .setViewportSize(1440, 900));
            Page page = context.newPage();
            observeWorkerLogs(context, page);
            page.onWebSocket(ws -> {
                activeSockets[0]++;
                ws.onClose(closed -> activeSockets[0]--);
            });
            page.onPageError(errors::add);
            try {
                page.navigate(base, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                assertEquals(401, context.request().get(api + "/api/sensors").status());
                page.locator("#login-user").fill(username);
                page.locator("#login-password").fill(password);
                page.locator("#login-submit").click();
                ready(page);
                String token = (String) page.evaluate("() => auth.token");
                apiHeaders = Map.of("Authorization", "Bearer " + token);
                System.out.println("PASS: login and rejection of unauthenticated API requests");

                page.waitForFunction("() => Boolean(navigator.serviceWorker.controller)", null,
                        new Page.WaitForFunctionOptions().setTimeout(45000));
                assertEquals(3, page.locator(".site").count());

                APIResponse manifestResp = context.request().get(base + "/manifest.webmanifest");
                assertTrue(manifestResp.headers().get("content-type").contains("application/manifest+json"));
                JsonObject manifest = Jsons.object(manifestResp.text());
                JsonArray icons = manifest.getJsonArray("icons");
                for (int i = 0; i < icons.size(); i++) {
                    assertEquals(200, context.request().get(base + icons.getJsonObject(i).getString("src")).status());
                }
                APIResponse sw = context.request().get(base + "/sw.js");
                assertTrue(sw.headers().get("content-type").contains("javascript"));
                assertTrue(sw.headers().get("cache-control").matches(".*(no-cache|no-store).*"));

                CDPSession cdp = context.newCDPSession(page);
                JsonElement appManifest = cdp.send("Page.getAppManifest");
                assertTrue(appManifest.getAsJsonObject().getAsJsonArray("errors").isEmpty(), "manifest errors");
                installability(playwright, launch);
                System.out.println("PASS: manifest, icon responses, worker headers and installability");

                if ("1".equals(System.getenv("PWA_TEST_ACTIONS"))) {
                    APIResponse faultResp = context.request().get(api + "/api/dev/faults",
                            com.microsoft.playwright.options.RequestOptions.create().setHeader("Authorization", apiHeaders.get("Authorization")));
                    JsonArray faults = sensorsOf(faultResp.text());
                    JsonArray incidents = Jsons.array(context.request().get(api + "/api/incidents?status=open&limit=200",
                            com.microsoft.playwright.options.RequestOptions.create().setHeader("Authorization", apiHeaders.get("Authorization"))).text());
                    JsonObject selected = null;
                    for (int i = 0; i < faults.size(); i++) {
                        JsonObject s = faults.getJsonObject(i);
                        String id = s.getString("sensorId");
                        boolean hasIncident = incidents.stream().anyMatch(inc -> id.equals(Jsons.str(inc.asJsonObject(), "sensorId")));
                        if ("none".equals(Jsons.str(s, "fault")) && !hasIncident) {
                            selected = s;
                            break;
                        }
                    }
                    assertTrue(selected != null, "Need an idle sensor without an open incident");
                    savedFaultSensor = selected.getString("sensorId");
                    savedFaultValue = "none";
                    tile(page, savedFaultSensor).locator("[data-fault=\"door_open\"]").click();
                    page.locator("#open-incidents .incident.m-door")
                            .filter(new com.microsoft.playwright.Locator.FilterOptions()
                                    .setHas(page.locator(".who", new Page.LocatorOptions().setHasText(savedFaultSensor))))
                            .waitFor(new com.microsoft.playwright.Locator.WaitForOptions().setTimeout(20000));
                    System.out.println("PASS: real door incident available for offline and mobile checks");
                }

                for (int[] vp : List.of(new int[]{1440, 900}, new int[]{1024, 768}, new int[]{768, 1024},
                        new int[]{390, 844}, new int[]{844, 390})) {
                    int width = vp[0];
                    page.setViewportSize(width, vp[1]);
                    page.waitForTimeout(350);
                    assertTrue((Boolean) page.evaluate("() => document.documentElement.scrollWidth <= innerWidth"),
                            "Horizontal overflow at " + width);
                    assertTrue((Boolean) page.locator(".faults button").evaluateAll(
                            "els => els.every(el => { const b = el.getBoundingClientRect(); return b.height >= 44 && b.width >= 42; })"),
                            "Touch target too small at " + width);
                    com.microsoft.playwright.Locator ack = page.locator(".btn-ack:visible").first();
                    if (ack.count() > 0) {
                        ack.click();
                        com.microsoft.playwright.Locator form = page.locator(".ack-form:visible").first();
                        form.locator("textarea").fill("PWA layout check");
                        assertTrue((Boolean) page.evaluate("() => document.documentElement.scrollWidth <= innerWidth"),
                                "Open form overflow at " + width);
                        form.getByRole(AriaRole.BUTTON, new com.microsoft.playwright.Locator.GetByRoleOptions()
                                .setName("Annuler").setExact(true)).click();
                    }
                    page.screenshot(new Page.ScreenshotOptions().setPath(output.resolve("layout-" + width + ".png")).setFullPage(true));
                    System.out.println("PASS: responsive layout and actions at " + width + "x" + vp[1]);
                }

                @SuppressWarnings("unchecked")
                List<String> cached = (List<String>) page.evaluate("async () => {"
                        + " const entries = [];"
                        + " for (const name of await caches.keys())"
                        + "   for (const req of await (await caches.open(name)).keys()) entries.push(req.url);"
                        + " return entries; }");
                assertTrue(cached.stream().anyMatch(u -> java.net.URI.create(u).getPath().equals("/monitor.js")));
                assertTrue(cached.stream().noneMatch(u -> java.net.URI.create(u).getPath().matches("^/(api|ws)(/.*)?$")));
                System.out.println("PASS: cache has shell assets and no operational API/WebSocket data");

                offlineAndRecovery(page, context);

                page.locator("#logout").click();
                page.waitForFunction("() => !document.querySelector('#login').hidden");
                assertEquals(0, page.locator(".tile").count());
                assertEquals(null, page.evaluate("() => sessionStorage.getItem('coldtrace.session')"));
                System.out.println("PASS: logout clears the session and displayed data");
            } finally {
                context.setOffline(false);
                page.unrouteAll();
                if (savedFaultSensor != null) {
                    APIResponse restore = context.request().post(api + "/api/dev/faults",
                            com.microsoft.playwright.options.RequestOptions.create().setHeader("Authorization", apiHeaders.get("Authorization"))
                                    .setData(Map.of("sensorId", savedFaultSensor, "fault", savedFaultValue)));
                    assertEquals(200, restore.status(), "Restore tested sensor");
                }
                context.close();
            }

            updateAndActivate(browser);
            browser.close();
            Files.writeString(output.resolve("pwa-results.json"),
                    "{\"errors\":" + errors.size() + ",\"workerErrors\":" + workerErrors.size() + "}");
            assertTrue(errors.isEmpty(), "page errors: " + errors);
        }
    }

    private void offlineAndRecovery(Page page, BrowserContext context) {
        context.setOffline(true);
        page.waitForFunction("() => document.querySelector('#connection-status').textContent.includes('Browser offline')");
        assertTrue((Boolean) page.locator(".t-val").evaluateAll("els => els.every(e => e.textContent === '--')"));
        assertTrue((Boolean) page.locator(".faults button, .btn-ack, .ack-form [type=submit], #clear-faults")
                .evaluateAll("els => els.every(e => e.disabled)"));
        assertTrue((Boolean) page.evaluate("async () => { try { await getJson('/api/dev/faults/clear', { method: 'POST' }); return false; } catch { return true; } }"));
        System.out.println("PASS: offline readings hidden, controls disabled, mutation blocked before fetch");

        page.reload(new Page.ReloadOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
        page.waitForFunction("() => document.querySelector('#connection-status').textContent.includes('Live monitoring unavailable')",
                null, new Page.WaitForFunctionOptions().setPollingInterval(100).setTimeout(10000));
        assertEquals(0, page.locator(".tile").count());
        System.out.println("PASS: offline reload serves shell without resurrecting saved data");

        context.setOffline(false);
        ready(page);
        page.waitForFunction("() => document.querySelectorAll('#feed li').length > 0");
        System.out.println("PASS: online recovery refreshes data and controls");

        page.route("**/api/**", route -> route.abort("connectionrefused"));
        page.evaluate("() => poll()");
        page.waitForFunction("() => document.querySelector('#connection-status').textContent.includes('Backend unavailable')");
        assertEquals(true, page.evaluate("() => navigator.onLine"));
        assertTrue((Boolean) page.locator(".t-val").evaluateAll("els => els.every(e => e.textContent === '--')"));
        System.out.println("PASS: backend failure detected even when navigator.onLine stays true");

        page.unrouteAll();
        page.evaluate("() => poll()");
        ready(page);
        System.out.println("PASS: backend recovery restores the dashboard without reload");

        page.evaluate("() => alertSocket.close()");
        page.waitForFunction("() => document.querySelector('#connection-status').textContent.includes('Alert link disconnected')",
                null, new Page.WaitForFunctionOptions().setPollingInterval(50));
        assertTrue((Boolean) page.evaluate("() => canOperate()"));
        ready(page);
        assertTrue(activeSockets[0] <= 1, "Duplicate WebSocket connections after recovery");
        System.out.println("PASS: WebSocket-only interruption distinct from REST failure; link reconnects");

        @SuppressWarnings("unchecked")
        List<String> keys = (List<String>) page.locator("#feed li").evaluateAll("items => items.map(i => i.dataset.event)");
        assertEquals(keys.size(), keys.stream().distinct().count(), "duplicated history events");
    }

    /** Chrome blocks install in incognito; check real eligibility in a temporary normal profile. */
    private void installability(Playwright playwright, BrowserType.LaunchOptions launch) throws Exception {
        Path profile = Files.createTempDirectory("coldtrace-install-check-");
        BrowserContext install = playwright.chromium().launchPersistentContext(profile,
                new BrowserType.LaunchPersistentContextOptions().setHeadless(launch.headless));
        try {
            Page p = install.pages().isEmpty() ? install.newPage() : install.pages().get(0);
            p.navigate(base, new Page.NavigateOptions().setWaitUntil(WaitUntilState.LOAD));
            p.waitForFunction("() => Boolean(navigator.serviceWorker.controller)", null,
                    new Page.WaitForFunctionOptions().setTimeout(45000));
            CDPSession cdp = install.newCDPSession(p);
            JsonElement eligibility = cdp.send("Page.getInstallabilityErrors");
            assertTrue(eligibility.getAsJsonObject().getAsJsonArray("installabilityErrors").isEmpty(),
                    "installability errors");
        } finally {
            install.close();
        }
    }

    /** Two shell deployments on an isolated localhost origin: new worker waits, update activates, only obsolete caches go. */
    private void updateAndActivate(Browser browser) throws Exception {
        final String[] version = {"update-a"};
        Map<String, String> types = Map.of(".js", "application/javascript", ".css", "text/css",
                ".html", "text/html", ".webmanifest", "application/manifest+json", ".png", "image/png");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String route = exchange.getRequestURI().getPath();
            Path file = frontRoot.resolve(route.equals("/") ? "index.html" : route.substring(1)).normalize();
            if (!file.startsWith(frontRoot) || !Files.exists(file) || route.startsWith("/api/") || route.equals("/ws/alerts")) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            byte[] content = Files.readAllBytes(file);
            String text = new String(content, StandardCharsets.UTF_8);
            if (route.equals("/") || route.equals("/index.html")) {
                // Keep only pwa.js: monitor.js needs the real backend, and reports.js / notify.js / Chart.js
                // depend on monitor.js's "auth", so leaving them in would throw "auth is not defined".
                text = text.replaceAll("<script src=\"(vendor/chart\\.umd\\.min|monitor|reports|notify)\\.js\"( defer)?></script>\\s*", "");
                content = text.getBytes(StandardCharsets.UTF_8);
            } else if (route.equals("/sw.js")) {
                text = text.replaceAll("CACHE_PREFIX \\+ \"[^\"]+\"", "CACHE_PREFIX + \"" + version[0] + "\"");
                content = text.getBytes(StandardCharsets.UTF_8);
            } else if (route.equals("/monitor.css")) {
                content = (text + "\n/* " + version[0] + " */").getBytes(StandardCharsets.UTF_8);
            }
            // The type of the file served, not of the URL: "/" is index.html, and sent as octet-stream Chromium
            // would treat it as a download and abort the navigation (net::ERR_ABORTED).
            String name = file.getFileName().toString();
            String ext = name.contains(".") ? name.substring(name.lastIndexOf('.')) : "";
            exchange.getResponseHeaders().set("Content-Type", types.getOrDefault(ext, "application/octet-stream"));
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.sendResponseHeaders(200, content.length);
            exchange.getResponseBody().write(content);
            exchange.close();
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        BrowserContext update = browser.newContext();
        try {
            Page p = update.newPage();
            observeWorkerLogs(update, p);
            p.onPageError(errors::add);
            p.navigate(origin, new Page.NavigateOptions().setWaitUntil(WaitUntilState.LOAD));
            p.waitForFunction("() => Boolean(navigator.serviceWorker.controller)", null,
                    new Page.WaitForFunctionOptions().setTimeout(45000));
            p.evaluate("async () => { await caches.open('coldtrace-shell-obsolete'); await caches.open('unrelated-cache'); }");
            version[0] = "update-b";
            p.evaluate("async () => (await navigator.serviceWorker.getRegistration()).update()");
            p.waitForFunction("async () => Boolean((await navigator.serviceWorker.getRegistration()).waiting)", null,
                    new Page.WaitForFunctionOptions().setTimeout(20000));
            p.waitForFunction("() => !document.querySelector('#pwa-update').hidden");
            p.evaluate("() => { const f = document.createElement('form'); f.className = 'ack-form'; f.id = 'test-unsaved'; document.body.append(f); }");
            p.locator("#update-app").click();
            assertTrue((Boolean) p.evaluate("async () => Boolean((await navigator.serviceWorker.getRegistration()).waiting)"));
            System.out.println("PASS: new worker waits and update protects an unfinished acknowledgement form");

            p.locator("#test-unsaved").evaluate("form => { const w = document.createElement('div'); w.hidden = true; form.replaceWith(w); w.append(form); }");
            p.locator("#update-app").click();
            p.waitForFunction("async () => (await caches.keys()).includes('coldtrace-shell-update-b')", null,
                    new Page.WaitForFunctionOptions().setTimeout(20000));
            p.waitForFunction("async () => !(await caches.keys()).includes('coldtrace-shell-update-a')");
            @SuppressWarnings("unchecked")
            List<String> names = (List<String>) p.evaluate("() => caches.keys()");
            assertTrue(!names.contains("coldtrace-shell-obsolete"));
            assertTrue(names.contains("unrelated-cache"));
            assertTrue(update.request().get(origin + "/monitor.css").text().contains("update-b"));
            update.setOffline(true);
            p.reload(new Page.ReloadOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            assertTrue((Boolean) p.evaluate("async () => (await (await fetch('/monitor.css')).text()).includes('update-b')"));
            System.out.println("PASS: explicit update activates new offline assets and removes only obsolete ColdTrace caches");
            assertTrue(workerErrors.isEmpty(), "service-worker errors: " + workerErrors);
        } finally {
            update.close();
            server.stop(0);
        }
    }

    private void observeWorkerLogs(BrowserContext context, Page page) {
        CDPSession session = context.newCDPSession(page);
        session.send("Log.enable");
        session.on("Log.entryAdded", event -> {
            JsonObject entry = Jsons.object(event.getAsJsonObject().get("entry").toString());
            String level = Jsons.str(entry, "level");
            String source = Jsons.str(entry, "source");
            String url = entry.containsKey("url") ? Jsons.str(entry, "url") : "";
            if ("error".equals(level) && ("worker".equals(source) || (url != null && url.contains("/sw.js")))) {
                workerErrors.add(Jsons.str(entry, "text"));
            }
        });
    }

    private void ready(Page page) {
        page.waitForFunction("() => document.querySelectorAll('.tile').length === 10 && "
                        + "document.querySelector('#chip-api.ok') && document.querySelector('#chip-ws.ok')",
                null, new Page.WaitForFunctionOptions().setTimeout(45000));
    }

    private com.microsoft.playwright.Locator tile(Page page, String id) {
        return page.locator(".tile").filter(new com.microsoft.playwright.Locator.FilterOptions()
                .setHas(page.locator(".tile-id", new Page.LocatorOptions().setHasText(Pattern.compile("^" + id + "$")))));
    }

    private static JsonArray sensorsOf(String body) {
        var structure = Jsons.parse(body);
        if (structure instanceof JsonArray a) {
            return a;
        }
        return ((JsonObject) structure).getJsonArray("sensors");
    }
}
