package dev.tethium.images;

import dev.tethium.core.SessionStore;
import dev.tethium.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/** The monthly image limit: calls are held back before they go out and charged by real usage after. */
class ImageBillingTest {
    @TempDir Path dir;

    @Test void costFollowsTokenUsage() {
        var usage = Json.object("input_tokens", 1000, "output_tokens", 10000, "input_tokens_details", Json.object("text_tokens", 200, "image_tokens", 800));
        assertEquals((200 * 5 + 800 * 8 + 10000 * 30) / 1e6, ImageBilling.cost(usage), 1e-9);
    }

    @Test void noKeyOrLimitMeansNoImages() throws Exception {
        try (var store = new SessionStore(dir.resolve("t.db"))) {
            var billing = new ImageBilling(dir, store);
            assertThrows(IllegalStateException.class, () -> billing.reserve("s", Json.object("size", "1024x1024", "quality", "high")));
            billing.configure(Json.object("apiKey", "sk-test"));
            var e = assertThrows(IllegalStateException.class, () -> billing.reserve("s", Json.object("size", "1024x1024", "quality", "high")));
            assertTrue(e.getMessage().contains("лимит"), e.getMessage());
        }
    }

    @Test void theLimitStopsCallsAndRecordsCountAgainstIt() throws Exception {
        try (var store = new SessionStore(dir.resolve("t.db"))) {
            var billing = new ImageBilling(dir, store);
            billing.configure(Json.object("apiKey", "sk-test", "monthlyLimit", 0.4));
            var first = billing.reserve("s", Json.object("size", "1024x1024", "quality", "high", "n", 1));
            assertEquals("sk-test", first.path("apiKey").asText());
            // The held-back bound of a running call counts: a second high call no longer fits.
            assertThrows(IllegalStateException.class, () -> billing.reserve("s", Json.object("size", "1024x1024", "quality", "high", "n", 1)));
            billing.record("p", "s", Json.object("reservation", first.path("reservation").asText(), "usage", Json.object("input_tokens", 50, "output_tokens", 10000), "count", 1));
            assertEquals(0.30025, billing.state().path("spent").asDouble(), 1e-4);
            assertEquals(1, billing.state().path("images").asLong());
            assertThrows(IllegalStateException.class, () -> billing.reserve("s", Json.object("size", "1024x1024", "quality", "high", "n", 1)));
            var cheap = billing.reserve("s", Json.object("size", "1024x1024", "quality", "low", "n", 1));
            billing.record("p", "s", Json.object("reservation", cheap.path("reservation").asText(), "failed", true));
            assertEquals(0.30025, billing.state().path("spent").asDouble(), 1e-4);
        }
    }
}
