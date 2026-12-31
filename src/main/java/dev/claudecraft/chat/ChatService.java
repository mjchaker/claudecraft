package dev.claudecraft.chat;

import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import dev.claudecraft.ClaudeCraftPlugin;
import dev.claudecraft.LlmService;
import dev.claudecraft.util.ChatText;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.entity.Player;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Per-player conversations with Claude over in-game chat.
 */
public final class ChatService {

    private record Turn(boolean user, String text) {}

    /** One player's rolling conversation plus the bookkeeping for rate limiting. Guarded by its own monitor. */
    private static final class History {
        final Deque<Turn> turns = new ArrayDeque<>();
        long lastAskedAt;
        long lastUsedAt;
        boolean inFlight;
    }

    private final ClaudeCraftPlugin plugin;
    private final Map<UUID, History> histories = new ConcurrentHashMap<>();

    public ChatService(ClaudeCraftPlugin plugin) {
        this.plugin = plugin;
    }

    /** Handles a player message asynchronously; never blocks the calling thread on the API. */
    public void ask(Player player, String message) {
        History history = histories.computeIfAbsent(player.getUniqueId(), k -> new History());
        long now = System.currentTimeMillis();
        long cooldownMs = Math.max(0, plugin.getConfig().getInt("chat.cooldown-seconds", 3)) * 1000L;

        synchronized (history) {
            if (history.inFlight) {
                player.sendMessage(ChatColor.RED + "[Claude] I'm still answering your last question.");
                return;
            }
            long wait = history.lastAskedAt + cooldownMs - now;
            if (wait > 0 && !player.hasPermission("claudecraft.bypass-cooldown")) {
                player.sendMessage(ChatColor.RED + "[Claude] Please wait " + (wait + 999) / 1000 + "s before asking again.");
                return;
            }
            history.lastAskedAt = now;
            history.lastUsedAt = now;
            history.inFlight = true;
        }

        player.sendMessage(ChatColor.GRAY + "" + ChatColor.ITALIC + "Claude is thinking...");
        plugin.executor().submit(() -> {
            try {
                String reply = request(player, message, history);
                int limit = Math.max(1, plugin.getConfig().getInt("chat.history-limit", 10)) * 2;
                synchronized (history) {
                    history.turns.addLast(new Turn(true, message));
                    history.turns.addLast(new Turn(false, reply));
                    while (history.turns.size() > limit) {
                        history.turns.pollFirst();
                    }
                    history.lastUsedAt = System.currentTimeMillis();
                }
                deliver(player, reply);
            } catch (RateLimitException e) {
                plugin.getLogger().warning("Chat request rate-limited: " + e.getMessage());
                sendSync(player, ChatColor.RED + "[Claude] I'm getting too many requests right now - try again in a moment.");
            } catch (AnthropicServiceException e) {
                plugin.getLogger().warning("Chat request failed (" + e.statusCode() + "): " + e.getMessage());
                sendSync(player, ChatColor.RED + "[Claude] Sorry, the API returned an error (" + e.statusCode() + ").");
            } catch (Throwable e) {
                plugin.getLogger().warning("Chat request failed: " + e);
                sendSync(player, ChatColor.RED + "[Claude] Sorry, something went wrong talking to the API.");
            } finally {
                synchronized (history) {
                    history.inFlight = false;
                }
            }
        });
    }

    /** Forgets a player's conversation. Returns true if there was one. */
    public boolean clearHistory(UUID player) {
        History history = histories.remove(player);
        if (history == null) {
            return false;
        }
        synchronized (history) {
            return !history.turns.isEmpty();
        }
    }

    /** Drops conversations idle for longer than chat.history-ttl-minutes. Safe to call from any thread. */
    public void expireIdleHistories() {
        int ttlMinutes = plugin.getConfig().getInt("chat.history-ttl-minutes", 120);
        if (ttlMinutes <= 0) {
            return;
        }
        long cutoff = System.currentTimeMillis() - ttlMinutes * 60_000L;
        histories.entrySet().removeIf(entry -> {
            History h = entry.getValue();
            synchronized (h) {
                return !h.inFlight && h.lastUsedAt < cutoff;
            }
        });
    }

    private String request(Player player, String message, History history) {
        LlmService llm = plugin.llm();
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(llm.chatModel())
                .maxTokens(plugin.getConfig().getLong("chat.max-tokens", 4000L))
                .system(plugin.getConfig().getString("chat.system-prompt", "You are a helpful Minecraft assistant.")
                        + "\nYou are currently talking to the player named " + player.getName() + ".")
                .thinking(ThinkingConfigAdaptive.builder().build());
        llm.chatOutput().ifPresent(b::outputConfig);

        List<Turn> snapshot;
        synchronized (history) {
            snapshot = new ArrayList<>(history.turns);
        }
        for (Turn t : snapshot) {
            if (t.user()) {
                b.addUserMessage(t.text());
            } else {
                b.addAssistantMessage(t.text());
            }
        }
        b.addUserMessage(message);

        Message response = llm.client().messages().create(b.build());
        llm.record(response);

        boolean refused = response.stopReason().map(sr -> sr.equals(StopReason.REFUSAL)).orElse(false);
        if (refused) {
            return "I can't help with that one.";
        }
        String text = response.content().stream()
                .flatMap(block -> block.text().stream())
                .map(t -> t.text())
                .collect(Collectors.joining("\n"))
                .trim();
        return text.isEmpty() ? "(no reply)" : text;
    }

    private void deliver(Player player, String reply) {
        boolean broadcast = plugin.getConfig().getBoolean("chat.broadcast", false);
        String prefix = ChatColor.LIGHT_PURPLE + "[Claude] " + ChatColor.RESET;
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (String line : ChatText.plain(reply).split("\n")) {
                if (line.isBlank()) {
                    continue;
                }
                if (broadcast) {
                    Bukkit.broadcastMessage(prefix + line);
                } else if (player.isOnline()) {
                    player.sendMessage(prefix + line);
                }
            }
        });
    }

    private void sendSync(Player player, String message) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                player.sendMessage(message);
            }
        });
    }
}
