package dev.claudecraft.command;

import dev.claudecraft.ClaudeCraftPlugin;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.List;
import java.util.stream.Collectors;

/** {@code /claudecraft reload|stats|version} - operator administration. */
public final class ClaudeCraftCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUBCOMMANDS = List.of("reload", "stats", "version");

    private final ClaudeCraftPlugin plugin;

    public ClaudeCraftCommand(ClaudeCraftPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "" : args[0].toLowerCase();
        switch (sub) {
            case "reload" -> {
                String error = plugin.reload();
                if (error != null) {
                    sender.sendMessage(ChatColor.RED + "Config reloaded, but the API client could not be rebuilt: "
                            + error + ". The previous client is still in use.");
                } else {
                    sender.sendMessage(ChatColor.GREEN + "ClaudeCraft reloaded. Chat model: " + plugin.llm().chatModel()
                            + ", bot model: " + plugin.llm().botModel() + ".");
                }
            }
            case "stats" -> sender.sendMessage(ChatColor.AQUA + "API usage since startup: " + ChatColor.RESET
                    + plugin.llm().statsLine());
            case "version" -> sender.sendMessage(ChatColor.AQUA + "ClaudeCraft "
                    + plugin.getDescription().getVersion() + " (API " + plugin.getDescription().getAPIVersion() + ")");
            default -> sender.sendMessage(ChatColor.YELLOW + "Usage: /" + label + " <reload|stats|version>");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return SUBCOMMANDS.stream()
                    .filter(s -> s.startsWith(args[0].toLowerCase()))
                    .collect(Collectors.toList());
        }
        return List.of();
    }
}
