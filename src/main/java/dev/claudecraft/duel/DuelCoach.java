package dev.claudecraft.duel;

import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import dev.claudecraft.ClaudeCraftPlugin;
import dev.claudecraft.LlmService;
import dev.claudecraft.util.ChatText;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/** Asks Claude for a tactic and a line of banter. Blocking, so call it off the server thread. */
final class DuelCoach {

    /** Either part may be null if Claude's answer did not contain it. */
    record Advice(Tactic tactic, String line) {}

    private static final int MAX_LINE = 160;

    private final ClaudeCraftPlugin plugin;

    DuelCoach(ClaudeCraftPlugin plugin) {
        this.plugin = plugin;
    }

    Advice ask(String opponent, String situation) {
        LlmService llm = plugin.llm();
        String tactics = Arrays.stream(Tactic.values())
                .map(t -> t.name() + " (" + t.description + ")").collect(Collectors.joining(", "));
        Message response = llm.client().messages().create(MessageCreateParams.builder()
                .model(llm.chatModel())
                .maxTokens(2000L)
                .thinking(ThinkingConfigAdaptive.builder().build())
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                .system(plugin.getConfig().getString("duel.system-prompt", "You are duelling a player in Minecraft.")
                        + "\nTactics: " + tactics + ".\nAnswer with exactly two lines:\n"
                        + "TACTIC: <one of the names above>\nSAY: <one short line of chat>")
                .addUserMessage("Opponent: " + opponent + ". " + situation)
                .build());
        llm.record(response);
        return parse(response.content().stream().flatMap(b -> b.text().stream())
                .map(t -> t.text()).collect(Collectors.joining("\n")));
    }

    static Advice parse(String text) {
        Tactic tactic = null;
        String line = null;
        for (String raw : ChatText.plain(text).split("\n")) {
            String s = raw.trim();
            String upper = s.toUpperCase(Locale.ROOT);
            if (upper.startsWith("TACTIC:")) {
                String name = upper.substring(7).trim().replace(' ', '_');
                tactic = Arrays.stream(Tactic.values()).filter(t -> name.startsWith(t.name())).findFirst().orElse(tactic);
            } else if (upper.startsWith("SAY:") && s.length() > 4) {
                line = s.substring(4).trim();
                if (line.length() > MAX_LINE) {
                    line = line.substring(0, MAX_LINE).trim() + "...";
                }
            }
        }
        return new Advice(tactic, line == null || line.isEmpty() ? null : line);
    }
}
