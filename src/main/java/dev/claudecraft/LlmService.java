package dev.claudecraft;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.Timeout;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Usage;
import org.bukkit.configuration.file.FileConfiguration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * The connector to the Anthropic API. Builds a single shared client from the
 * plugin config (falling back to the ANTHROPIC_API_KEY environment variable),
 * resolves the per-feature model/effort settings, and keeps running token
 * usage counters for {@code /claudecraft stats}.
 */
public final class LlmService {

    public static final String DEFAULT_MODEL = "claude-opus-5-6";

    private final AnthropicClient client;
    private final String chatModel;
    private final String botModel;
    private final Optional<OutputConfig> chatOutput;
    private final Optional<OutputConfig> botOutput;
    private final CacheControlEphemeral cacheControl;

    private final AtomicLong requests = new AtomicLong();
    private final AtomicLong inputTokens = new AtomicLong();
    private final AtomicLong outputTokens = new AtomicLong();
    private final AtomicLong cacheReadTokens = new AtomicLong();
    private final AtomicLong cacheWriteTokens = new AtomicLong();

    public LlmService(ClaudeCraftPlugin plugin) {
        FileConfiguration c = plugin.getConfig();
        String key = c.getString("api-key", "");
        if (key == null || key.isBlank()) {
            key = System.getenv("ANTHROPIC_API_KEY");
        }
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("No Anthropic API key configured");
        }
        Duration quiet = Duration.ofSeconds(Math.max(30, c.getInt("api.timeout-seconds", 600)));
        this.client = AnthropicOkHttpClient.builder()
                .apiKey(key)
                .maxRetries(Math.max(0, c.getInt("api.max-retries", 3)))
                // Replies are streamed, so a long one is fine as long as data keeps arriving.
                .timeout(Timeout.builder().read(quiet).request(quiet.multipliedBy(3)).build())
                .build();

        String base = orDefault(c.getString("model"), DEFAULT_MODEL);
        this.chatModel = orDefault(c.getString("chat.model"), base);
        this.botModel = orDefault(c.getString("bot.model"), base);
        this.chatOutput = effort(c.getString("chat.effort", "low"));
        this.botOutput = effort(c.getString("bot.effort", "high"));

        CacheControlEphemeral.Builder cc = CacheControlEphemeral.builder();
        if ("1h".equalsIgnoreCase(orDefault(c.getString("api.cache-ttl"), "5m"))) {
            cc.ttl(CacheControlEphemeral.Ttl.TTL_1H);
        }
        this.cacheControl = cc.build();
    }

    public AnthropicClient client() {
        return client;
    }

    public String chatModel() {
        return chatModel;
    }

    public String botModel() {
        return botModel;
    }

    /** Effort setting for chat, if configured to something other than the API default. */
    public Optional<OutputConfig> chatOutput() {
        return chatOutput;
    }

    /** Effort setting for the bot loop, if configured to something other than the API default. */
    public Optional<OutputConfig> botOutput() {
        return botOutput;
    }

    /** The cache-control marker to put on prompt-cache breakpoints. */
    public CacheControlEphemeral cacheControl() {
        return cacheControl;
    }

    /**
     * Sends a request and streams the reply, which allows replies too long for a plain request.
     * Returns null if {@code cancelled} turned true before the reply was complete.
     *
     * <p>A reply cut off by max_tokens comes back with its usage and stop reason but no content:
     * its last block is incomplete, so none of it can be run or sent back.
     */
    public Message stream(MessageCreateParams params, BooleanSupplier cancelled) {
        List<RawMessageStreamEvent> events = new ArrayList<>();
        try (StreamResponse<RawMessageStreamEvent> response = client.messages().createStreaming(params)) {
            Iterator<RawMessageStreamEvent> it = response.stream().iterator();
            while (it.hasNext()) {
                events.add(it.next());
                if (cancelled.getAsBoolean()) {
                    return null;
                }
            }
        }
        boolean cutOff = events.stream()
                .flatMap(e -> e.messageDelta().stream())
                .flatMap(d -> d.delta().stopReason().stream())
                .anyMatch(StopReason.MAX_TOKENS::equals);
        MessageAccumulator accumulator = MessageAccumulator.create();
        for (RawMessageStreamEvent e : events) {
            boolean content = e.contentBlockStart().isPresent() || e.contentBlockDelta().isPresent()
                    || e.contentBlockStop().isPresent();
            if (!cutOff || !content) {
                accumulator.accumulate(e);
            }
        }
        return accumulator.message();
    }

    // ------------------------------------------------------------------
    // Usage accounting
    // ------------------------------------------------------------------

    /** Records the token usage of a completed request. Thread-safe. */
    public void record(Message response) {
        Usage u = response.usage();
        requests.incrementAndGet();
        inputTokens.addAndGet(u.inputTokens());
        outputTokens.addAndGet(u.outputTokens());
        u.cacheReadInputTokens().ifPresent(cacheReadTokens::addAndGet);
        u.cacheCreationInputTokens().ifPresent(cacheWriteTokens::addAndGet);
    }

    public String statsLine() {
        long in = inputTokens.get(), read = cacheReadTokens.get(), write = cacheWriteTokens.get();
        long promptTotal = in + read + write;
        long hitPct = promptTotal == 0 ? 0 : Math.round(100.0 * read / promptTotal);
        return String.format(Locale.ROOT,
                "requests=%d, input=%,d (cache read %,d / written %,d, hit rate %d%%), output=%,d tokens",
                requests.get(), promptTotal, read, write, hitPct, outputTokens.get());
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static Optional<OutputConfig> effort(String level) {
        if (level == null) {
            return Optional.empty();
        }
        OutputConfig.Effort e = switch (level.trim().toLowerCase(Locale.ROOT)) {
            case "low" -> OutputConfig.Effort.LOW;
            case "medium" -> OutputConfig.Effort.MEDIUM;
            case "high" -> OutputConfig.Effort.HIGH;
            case "xhigh" -> OutputConfig.Effort.XHIGH;
            case "max" -> OutputConfig.Effort.MAX;
            default -> null;
        };
        return e == null ? Optional.empty() : Optional.of(OutputConfig.builder().effort(e).build());
    }
}
