package dev.claudecraft.bot;

import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.RedactedThinkingBlockParam;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingBlockParam;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlockParam;
import com.anthropic.models.messages.Usage;
import dev.claudecraft.ClaudeCraftPlugin;
import dev.claudecraft.LlmService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The agentic loop: sends the task to Claude with the bot's tools, executes
 * tool calls against the world, and feeds results back until the model is
 * done. Runs entirely on a worker thread; world access happens inside
 * {@link BotTools} on the main thread.
 *
 * <p>Prompt caching: the system prompt carries a cache breakpoint (which also
 * covers the tool definitions that precede it), and a second, moving
 * breakpoint sits on the newest tool-result message. Because the transcript is
 * append-only, every request re-reads the previous request's prefix from cache
 * and only pays full price for the newest turn.
 */
public final class BotAgent implements Runnable {

    /** One executed tool call, kept in plain form so it can be re-encoded with or without a cache marker. */
    private record ToolResult(String toolUseId, String content, boolean isError) {}

    /** How many over-long replies to recover from in one task; each one costs up to bot.max-tokens. */
    private static final int MAX_CUT_OFFS = 2;

    private static final String CUT_OFF_NOTE = "Your last reply was cut off because it was too long, so none of it "
            + "was carried out and no blocks were changed. Do not plan the whole build again. Pick the next part "
            + "(for example the foundation, or one tower) and build it now with a few tool calls, then continue "
            + "with the next part in your following reply.";

    private final ClaudeCraftPlugin plugin;
    private final LlmService llm;
    private final BotManager manager;
    private final BotTools tools;
    private final String task;
    private final String requester;
    private final Runnable onFinish;
    private final int maxIterations;
    private final long startedAt = System.currentTimeMillis();
    private volatile boolean cancelled;
    private volatile int iteration;

    public BotAgent(ClaudeCraftPlugin plugin, LlmService llm, BotManager manager,
                    BotTools tools, String task, String requester, Runnable onFinish) {
        this.plugin = plugin;
        this.llm = llm;
        this.manager = manager;
        this.tools = tools;
        this.task = task;
        this.requester = requester;
        this.onFinish = onFinish;
        this.maxIterations = Math.max(1, plugin.getConfig().getInt("bot.max-iterations", 40));
    }

    public void cancel() {
        cancelled = true;
    }

    public String task() {
        return task;
    }

    public int iteration() {
        return iteration;
    }

    public int maxIterations() {
        return maxIterations;
    }

    public long elapsedSeconds() {
        return (System.currentTimeMillis() - startedAt) / 1000;
    }

    @Override
    public void run() {
        long input = 0, output = 0, cacheRead = 0;
        try {
            tools.resetBudget();
            long[] totals = runLoop();
            input = totals[0];
            output = totals[1];
            cacheRead = totals[2];
        } catch (Throwable e) {
            plugin.getLogger().warning("Bot task failed: " + e);
            manager.broadcast("The bot ran into a problem and stopped: " + e.getMessage());
        } finally {
            plugin.getLogger().info(String.format(Locale.ROOT,
                    "Bot task finished after %d step(s) in %ds: %,d input tokens (%,d from cache), %,d output tokens",
                    iteration, elapsedSeconds(), input + cacheRead, cacheRead, output));
            onFinish.run();
        }
    }

    /** Returns {input tokens, output tokens, cache-read tokens} summed over the task. */
    private long[] runLoop() {
        List<Tool> toolDefs = tools.definitions();
        boolean narrate = plugin.getConfig().getBoolean("bot.narrate", true);
        long maxTokens = plugin.getConfig().getLong("bot.max-tokens", 64000L);
        // Current models return longer notes between tool calls as thinking blocks whose text
        // is empty unless display is "updates" (which still hides the reasoning itself).
        boolean progressUpdates = narrate && plugin.getConfig().getBoolean("bot.progress-updates", true);
        ThinkingConfigAdaptive.Builder thinkingConfig = ThinkingConfigAdaptive.builder();
        if (progressUpdates) {
            thinkingConfig.display(ThinkingConfigAdaptive.Display.of("updates"));
        }
        TextBlockParam system = TextBlockParam.builder()
                .text(plugin.getConfig().getString("bot.system-prompt", "You are a Minecraft bot."))
                .cacheControl(llm.cacheControl())
                .build();

        // Committed transcript (never edited) and the newest tool results, which are
        // re-encoded with the moving cache breakpoint on every request.
        List<MessageParam> history = new ArrayList<>();
        history.add(MessageParam.builder()
                .role(MessageParam.Role.USER)
                .content("Player " + requester + " has given you this task:\n\n" + task
                        + "\n\nStart by observing your surroundings, then plan and execute the task. "
                        + "When you are completely done, use say() to announce the result and stop.")
                .build());
        List<ToolResult> latestResults = List.of();
        int resultsIndex = -1;
        int cutOffs = 0;
        long[] totals = new long[3];

        for (int i = 0; i < maxIterations; i++) {
            if (cancelled) {
                manager.broadcast("Task cancelled.");
                return totals;
            }
            iteration = i + 1;

            MessageCreateParams.Builder params = MessageCreateParams.builder()
                    .model(llm.botModel())
                    .maxTokens(maxTokens)
                    .systemOfTextBlockParams(List.of(system))
                    .thinking(thinkingConfig.build())
                    .messages(requestMessages(history, latestResults, resultsIndex));
            if (progressUpdates) {
                params.putAdditionalHeader("anthropic-beta", "thinking-display-updates-2026-08-18");
            }
            llm.botOutput().ifPresent(params::outputConfig);
            for (Tool t : toolDefs) {
                params.addTool(t);
            }

            Message response = llm.stream(params.build(), () -> cancelled);
            if (response == null) {
                continue; // cancelled mid-reply; the loop head reports it
            }
            llm.record(response);
            Usage usage = response.usage();
            totals[0] += usage.inputTokens();
            totals[1] += usage.outputTokens();
            totals[2] += usage.cacheReadInputTokens().orElse(0L);

            if (response.stopReason().map(sr -> sr.equals(StopReason.MAX_TOKENS)).orElse(false)) {
                if (++cutOffs > MAX_CUT_OFFS) {
                    manager.broadcast("My plans for this task keep getting too long, so I had to stop. "
                            + "Try asking for one part at a time.");
                    return totals;
                }
                plugin.getLogger().info("Bot reply was cut off at " + maxTokens + " tokens; asking for a smaller step.");
                history.add(MessageParam.builder().role(MessageParam.Role.USER).content(CUT_OFF_NOTE).build());
                continue;
            }

            // The closing text usually repeats what say() has just announced.
            boolean repeatsAnnouncement = tools.announced()
                    && response.stopReason().map(sr -> sr.equals(StopReason.END_TURN)).orElse(false);

            List<ContentBlockParam> assistantEcho = new ArrayList<>();
            List<ToolResult> results = new ArrayList<>();

            for (ContentBlock block : response.content()) {
                block.text().ifPresent(text -> {
                    assistantEcho.add(ContentBlockParam.ofText(
                            TextBlockParam.builder().text(text.text()).build()));
                    if (narrate && !repeatsAnnouncement && !text.text().isBlank()) {
                        manager.broadcast(text.text().trim());
                    }
                });
                // Thinking blocks must be echoed back verbatim (with signatures) when
                // thinking is combined with tool use.
                block.thinking().ifPresent(thinking -> {
                    assistantEcho.add(ContentBlockParam.ofThinking(
                            ThinkingBlockParam.builder()
                                    .thinking(thinking.thinking())
                                    .signature(thinking.signature())
                                    .build()));
                    if (progressUpdates && !thinking.thinking().isBlank()) {
                        manager.broadcast(thinking.thinking().trim());
                    }
                });
                block.redactedThinking().ifPresent(redacted -> assistantEcho.add(
                        ContentBlockParam.ofRedactedThinking(
                                RedactedThinkingBlockParam.builder().data(redacted.data()).build())));
                block.toolUse().ifPresent(toolUse -> {
                    assistantEcho.add(ContentBlockParam.ofToolUse(ToolUseBlockParam.builder()
                            .id(toolUse.id())
                            .name(toolUse.name())
                            .input(toolUse._input())
                            .build()));
                    String result = cancelled
                            ? "ERROR: task was cancelled by an operator. Stop working now."
                            : tools.execute(toolUse.name(), toolUse._input());
                    results.add(new ToolResult(toolUse.id(), result, result.startsWith("ERROR:")));
                });
            }

            history.add(MessageParam.builder()
                    .role(MessageParam.Role.ASSISTANT)
                    .contentOfBlockParams(assistantEcho)
                    .build());

            StopReason stop = response.stopReason().orElse(null);
            if (stop != null && stop.equals(StopReason.TOOL_USE) && !results.isEmpty()) {
                resultsIndex = history.size();
                history.add(toolResultMessage(results, false));
                latestResults = results;
                continue;
            }
            if (stop != null && stop.equals(StopReason.REFUSAL)) {
                String why = response.stopDetails()
                        .flatMap(d -> d.category())
                        .map(c -> " (" + c + ")")
                        .orElse("");
                manager.broadcast("I can't do that task, sorry" + why + ".");
            }
            return totals; // done
        }

        manager.broadcast("I hit my step limit for this task - stopping here.");
        return totals;
    }

    /** The committed transcript, with the newest tool results carrying the moving cache breakpoint. */
    private List<MessageParam> requestMessages(List<MessageParam> history, List<ToolResult> latestResults,
                                               int resultsIndex) {
        if (latestResults.isEmpty()) {
            return history;
        }
        List<MessageParam> request = new ArrayList<>(history);
        request.set(resultsIndex, toolResultMessage(latestResults, true));
        return request;
    }

    private MessageParam toolResultMessage(List<ToolResult> results, boolean cacheLast) {
        List<ContentBlockParam> blocks = new ArrayList<>(results.size());
        for (int i = 0; i < results.size(); i++) {
            ToolResult r = results.get(i);
            ToolResultBlockParam.Builder b = ToolResultBlockParam.builder()
                    .toolUseId(r.toolUseId())
                    .content(r.content())
                    .isError(r.isError());
            if (cacheLast && i == results.size() - 1) {
                b.cacheControl(llm.cacheControl());
            }
            blocks.add(ContentBlockParam.ofToolResult(b.build()));
        }
        return MessageParam.builder()
                .role(MessageParam.Role.USER)
                .contentOfBlockParams(blocks)
                .build();
    }
}
