package dev.claudecraft.command;

import dev.claudecraft.duel.DuelManager;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.List;

/** {@code /duel easy|normal|hard|stop} - fight the bot. */
public final class DuelCommand implements CommandExecutor, TabCompleter {

    private static final List<String> OPTIONS = List.of("easy", "normal", "hard", "stop");

    private final DuelManager duels;

    public DuelCommand(DuelManager duels) {
        this.duels = duels;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can duel.");
            return true;
        }
        if (args.length != 1) {
            sender.sendMessage(ChatColor.YELLOW + "Usage: /" + label + " <easy|normal|hard|stop>");
            return true;
        }
        String error = args[0].equalsIgnoreCase("stop") ? duels.forfeit(player) : duels.challenge(player, args[0]);
        if (error != null) {
            sender.sendMessage(ChatColor.RED + error);
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return args.length != 1 ? List.of()
                : OPTIONS.stream().filter(s -> s.startsWith(args[0].toLowerCase())).toList();
    }
}
