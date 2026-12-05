package dev.tethium.cli;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tethium.images.ImageCli;
import dev.tethium.json.Json;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** `tethium-quota`: what is left of each executor's quota, for sessions that pace their own work by it. */
public final class QuotaCli {
    private static final String HELP = """
            tethium-quota — remaining executor quota as Tethium sees it (refreshed by the core about every minute).
              tethium-quota          one line per quota: executor, window, percent left, reset time
              tethium-quota --json   the same as JSON: {"claude":{"remainingPercent":71,"window":"7d","resetsAt":"..."},...}
            Buckets: claude (account), claude-fable (Fable's own weekly limit), codex. "guard" lines are the user's quota guards.
            """;

    public static void main(String[] argv) {
        try {
            boolean json = false;
            for (String a : argv) { if (a.equals("-h") || a.equals("--help")) { System.out.print(HELP); return; } if (a.equals("--json")) json = true; }
            String url = System.getenv("TETHIUM_TOOLS_URL"), auth = System.getenv("TETHIUM_TOOLS_AUTH");
            if (url == null || auth == null) throw new IllegalStateException("Запускайте из сессии Tethium: нет TETHIUM_TOOLS_URL/TETHIUM_TOOLS_AUTH");
            var quota = ImageCli.tool(url, auth, "quota_state", Json.object());
            var out = Json.object(); var lines = new StringBuilder();
            var time = DateTimeFormatter.ofPattern("dd.MM HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());
            for (var bucket : quota.path("buckets")) {
                JsonNode tightest = null;
                for (var w : bucket.path("windows")) if (tightest == null || w.path("remainingPercent").asInt() < tightest.path("remainingPercent").asInt()) tightest = w;
                for (var w : bucket.path("windows")) {
                    String window = window(w.path("durationMinutes").asLong());
                    String resets = w.path("resetsAt").asLong() > 0 ? time.format(Instant.ofEpochSecond(w.path("resetsAt").asLong())) : "?";
                    lines.append(String.format(Locale.ROOT, "%-13s %-4s %3d%% left  resets %s%s%n", bucket.path("id").asText(), window, w.path("remainingPercent").asInt(), resets,
                            bucket.path("limitReached").isTextual() ? "  (limit reached)" : ""));
                }
                if (tightest != null) out.set(bucket.path("id").asText(), Json.object("remainingPercent", tightest.path("remainingPercent").asInt(), "window", window(tightest.path("durationMinutes").asLong()),
                        "resetsAt", tightest.path("resetsAt").asLong() > 0 ? Instant.ofEpochSecond(tightest.path("resetsAt").asLong()).toString() : null, "limitReached", bucket.path("limitReached").isTextual()));
            }
            for (var g : quota.path("guards")) lines.append(String.format(Locale.ROOT, "guard         %s stops at %d%%%s%n", g.path("provider").asText(), g.path("threshold").asInt(), g.path("tripped").asBoolean() ? " (tripped)" : ""));
            if (!quota.path("error").asText().isEmpty()) lines.append("note: ").append(quota.path("error").asText()).append('\n');
            out.set("guards", quota.path("guards")); out.put("updatedAt", Instant.ofEpochMilli(quota.path("updatedAt").asLong()).toString());
            System.out.print(json ? Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(out) + "\n" : lines);
        } catch (Exception e) { System.err.println("tethium-quota: " + e.getMessage()); System.exit(1); }
    }
    private static String window(long minutes) { return minutes >= 1440 ? minutes / 1440 + "d" : minutes >= 60 ? minutes / 60 + "h" : minutes + "m"; }
}
