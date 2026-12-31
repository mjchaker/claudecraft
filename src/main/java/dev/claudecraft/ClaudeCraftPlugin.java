package dev.claudecraft;

import dev.claudecraft.bot.BotManager;
import dev.claudecraft.chat.ChatListener;
import dev.claudecraft.chat.ChatService;
import dev.claudecraft.command.AskCommand;
import dev.claudecraft.command.BotCommand;
import dev.claudecraft.command.ClaudeCraftCommand;
import dev.claudecraft.command.DuelCommand;
import dev.claudecraft.duel.DuelManager;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class ClaudeCraftPlugin extends JavaPlugin {

    private volatile LlmService llmService;
    private ChatService chatService;
    private BotManager botManager;
    private DuelManager duelManager;
    private ExecutorService executor;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        // One virtual thread per request: chat replies never queue behind a long
        // bot task, and blocked HTTP calls cost no platform threads.
        executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("ClaudeCraft-LLM-", 0).factory());

        String error = initLlm();
        if (error != null) {
            getLogger().severe("Failed to initialise the Anthropic client: " + error);
            getLogger().severe("Set api-key in config.yml or the ANTHROPIC_API_KEY environment variable.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        chatService = new ChatService(this);
        botManager = new BotManager(this);
        duelManager = new DuelManager(this);

        command("ask").setExecutor(new AskCommand(chatService));
        BotCommand botCommand = new BotCommand(botManager);
        command("bot").setExecutor(botCommand);
        command("bot").setTabCompleter(botCommand);
        ClaudeCraftCommand adminCommand = new ClaudeCraftCommand(this);
        command("claudecraft").setExecutor(adminCommand);
        command("claudecraft").setTabCompleter(adminCommand);

        DuelCommand duelCommand = new DuelCommand(duelManager);
        command("duel").setExecutor(duelCommand);
        command("duel").setTabCompleter(duelCommand);

        getServer().getPluginManager().registerEvents(duelManager, this);
        getServer().getPluginManager().registerEvents(new ChatListener(this, chatService), this);

        long sweep = 20L * 60 * 5; // every five minutes
        getServer().getScheduler().runTaskTimerAsynchronously(this, chatService::expireIdleHistories, sweep, sweep);

        getLogger().info("ClaudeCraft enabled. Chat model: " + llmService.chatModel()
                + ", bot model: " + llmService.botModel());
    }

    @Override
    public void onDisable() {
        if (duelManager != null) {
            duelManager.shutdown();
        }
        if (botManager != null) {
            botManager.shutdown();
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Re-reads config.yml and rebuilds the API client. Returns an error message,
     * or null on success. The previous client keeps serving if the new one fails.
     */
    public String reload() {
        reloadConfig();
        return initLlm();
    }

    private String initLlm() {
        try {
            llmService = new LlmService(this);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    private PluginCommand command(String name) {
        return Objects.requireNonNull(getCommand(name), "command " + name + " missing from plugin.yml");
    }

    public ExecutorService executor() {
        return executor;
    }

    public LlmService llm() {
        return llmService;
    }

    public BotManager bots() {
        return botManager;
    }

    public ChatService chat() {
        return chatService;
    }
}
