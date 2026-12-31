package dev.claudecraft.bot;

import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.Tool;
import dev.claudecraft.ClaudeCraftPlugin;
import dev.claudecraft.util.Sync;
import org.bukkit.Bukkit;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The bot's skills: everything the agent can do in the world. Each tool is
 * described to the model with a JSON schema. Execution follows one rule: the
 * server thread does the smallest possible amount of work (taking chunk
 * snapshots, queueing block edits), and everything else - parsing, rendering
 * the observation, waiting - happens on the worker thread via {@link Sync}.
 */
public final class BotTools {

    private static final int MIN_OBSERVE_RADIUS = 4;
    private static final int MAX_OBSERVE_RADIUS = 24;
    private static final int MAX_LISTED_GROUPS = 40;
    private static final int MAX_MOVE_DISTANCE = 128;
    private static final int MAX_INSPECT_VOLUME = 12_000;
    private static final int MAX_INSPECT_SIDE = 64;
    private static final int MAX_FILL_ITERATIONS = 1_000_000;

    private final ClaudeCraftPlugin plugin;
    private final BotManager manager;
    private final BlockEditor editor;
    private final List<BlockEditor.Change> journal = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger blockBudgetUsed = new AtomicInteger();
    private volatile boolean announced;

    public BotTools(ClaudeCraftPlugin plugin, BotManager manager, BlockEditor editor) {
        this.plugin = plugin;
        this.manager = manager;
        this.editor = editor;
    }

    /** Every block this task changed, oldest first. Only meaningful after the task finished. */
    List<BlockEditor.Change> journal() {
        synchronized (journal) {
            return List.copyOf(journal);
        }
    }

    // ------------------------------------------------------------------
    // Tool definitions (sent to the model)
    // ------------------------------------------------------------------

    public List<Tool> definitions() {
        List<Tool> tools = new ArrayList<>();

        tools.add(tool("observe",
                "Look around: returns your position, nearby players, a terrain heightmap of the "
                        + "surrounding columns (surface block and Y per column, run-length encoded), and a "
                        + "summary of notable non-terrain blocks nearby (existing builds, grouped by material "
                        + "with their bounding box). Call this before planning a build and again after major "
                        + "building steps to verify your work.",
                Map.of("radius", Map.of(
                        "type", "integer",
                        "minimum", MIN_OBSERVE_RADIUS,
                        "maximum", MAX_OBSERVE_RADIUS,
                        "description", "Optional half-width of the observed square in blocks (default "
                                + manager.observeRadius() + "). Larger is slower and uses more tokens.")),
                List.of()));

        tools.add(tool("inspect_region",
                "See every block in a box, layer by layer from the bottom up, as character grids with a "
                        + "legend that includes direction and shape (stairs, logs, doors, slabs). Use it to check "
                        + "your own work for gaps and wrongly turned blocks, to look inside or under things "
                        + "without breaking them, and to study an existing building before extending or "
                        + "matching it. At most " + MAX_INSPECT_VOLUME + " blocks and " + MAX_INSPECT_SIDE
                        + " per side in one call; inspect only the part you need.",
                Map.of(
                        "from", Map.of("type", "string",
                                "description", "One corner as \"x,y,z\" absolute block coordinates."),
                        "to", Map.of("type", "string",
                                "description", "The opposite corner as \"x,y,z\" (inclusive).")),
                List.of("from", "to")));

        tools.add(tool("move_to",
                "Walk/float to a position in the world. Use this to get within build range of the "
                        + "target area before placing blocks. Maximum " + MAX_MOVE_DISTANCE + " blocks per move.",
                Map.of("to", Map.of(
                        "type", "string",
                        "description", "Absolute target block coordinates as \"x,y,z\", e.g. \"120,64,-35\". "
                                + "Y should be the surface Y + 1 so you stand on the ground.")),
                List.of("to")));

        tools.add(tool("fill_region",
                "Fill a rectangular box between two corners with one material - the cheapest way to build "
                        + "floors, walls, roofs and hollow rooms. With hollow=true only the outer shell (all six "
                        + "faces) is filled and the inside is left untouched. Blocks that already match are "
                        + "skipped for free. The whole box must be within your build radius of "
                        + manager.maxBuildRadius() + " blocks and within the block budget.",
                Map.of(
                        "from", Map.of("type", "string",
                                "description", "One corner as \"x,y,z\" absolute block coordinates."),
                        "to", Map.of("type", "string",
                                "description", "The opposite corner as \"x,y,z\" (inclusive)."),
                        "material", Map.of("type", "string",
                                "description", "Bukkit material name, optionally with block states, e.g. "
                                        + "\"STONE_BRICKS\", \"OAK_LOG[axis=x]\", or \"AIR\" to clear the box."),
                        "hollow", Map.of("type", "boolean",
                                "description", "If true, fill only the outer shell. Default false.")),
                List.of("from", "to", "material")));

        tools.add(tool("place_blocks",
                "Place a batch of individual blocks. Use this for details (doors, windows, torches, "
                        + "stairs, decorations); use fill_region for anything rectangular. Blocks must be within "
                        + "your build radius of " + manager.maxBuildRadius()
                        + " blocks; move_to first if the site is far away.",
                Map.of("blocks", Map.of(
                        "type", "array",
                        "items", Map.of("type", "string"),
                        "description", "Each entry is \"x,y,z,MATERIAL\" with absolute block coordinates and a "
                                + "Bukkit material name, optionally with block states in brackets, e.g. "
                                + "\"100,64,-20,OAK_PLANKS\" or \"100,65,-20,OAK_STAIRS[facing=north]\".")),
                List.of("blocks")));

        tools.add(tool("break_blocks",
                "Remove blocks (set them to air). Use for clearing vegetation or terrain in the way, "
                        + "cutting door/window openings, or fixing mistakes. Bedrock cannot be broken.",
                Map.of("blocks", Map.of(
                        "type", "array",
                        "items", Map.of("type", "string"),
                        "description", "Each entry is \"x,y,z\" absolute block coordinates, e.g. \"100,65,-20\".")),
                List.of("blocks")));

        tools.add(tool("say",
                "Say something in the server chat as the bot. Use this to announce plans, progress "
                        + "on long builds, and the final result. Keep it to one or two short plain-text sentences.",
                Map.of("message", Map.of("type", "string", "description", "The chat message to send.")),
                List.of("message")));

        return tools;
    }

    private static Tool tool(String name, String description, Map<String, Object> properties, List<String> required) {
        Tool.InputSchema.Properties.Builder props = Tool.InputSchema.Properties.builder();
        for (Map.Entry<String, Object> e : properties.entrySet()) {
            props.putAdditionalProperty(e.getKey(), JsonValue.from(e.getValue()));
        }
        return Tool.builder()
                .name(name)
                .description(description)
                .inputSchema(Tool.InputSchema.builder()
                        .properties(props.build())
                        .required(required)
                        .build())
                .build();
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    /** Executes a tool call; always returns a human-readable result for the model. */
    public String execute(String name, JsonValue input) {
        try {
            return switch (name) {
                case "observe" -> observe(input);
                case "inspect_region" -> inspectRegion(input);
                case "move_to" -> moveTo(input);
                case "fill_region" -> fillRegion(input);
                case "place_blocks" -> placeBlocks(input);
                case "break_blocks" -> breakBlocks(input);
                case "say" -> say(input);
                default -> "ERROR: unknown tool " + name;
            };
        } catch (Exception e) {
            plugin.getLogger().warning("Bot tool '" + name + "' failed: " + e);
            return "ERROR: tool execution failed: " + e.getMessage();
        }
    }

    public void resetBudget() {
        blockBudgetUsed.set(0);
        synchronized (journal) {
            journal.clear();
        }
    }

    /** True if the bot has announced something in chat and has not changed any block since. */
    boolean announced() {
        return announced;
    }

    private int budgetRemaining() {
        return Math.max(0, manager.maxBlocksPerTask() - blockBudgetUsed.get());
    }

    // ------------------------------------------------------------------
    // observe
    // ------------------------------------------------------------------

    /**
     * Immutable picture of the world around the bot, captured on the server thread.
     * Chunk snapshots are thread-safe copies, so the (comparatively expensive)
     * heightmap and block scan happens on the worker thread afterwards.
     */
    private record Observation(String world, int bx, int by, int bz, int minY, int maxY,
                               boolean day, boolean storm, List<String> players,
                               ChunkSnapshot[][] chunks, int cx0, int cz0) {

        Material typeAt(int x, int y, int z) {
            return chunks[(x >> 4) - cx0][(z >> 4) - cz0].getBlockType(x & 15, y, z & 15);
        }

        /** Y of the topmost solid (or liquid) block in the column, and its material. */
        int surfaceY(int x, int z) {
            ChunkSnapshot chunk = chunks[(x >> 4) - cx0][(z >> 4) - cz0];
            int y = chunk.getHighestBlockYAt(x & 15, z & 15);
            y = Math.min(maxY - 1, Math.max(minY, y));
            while (y > minY && !isSurface(chunk.getBlockType(x & 15, y, z & 15))) {
                y--;
            }
            return y;
        }
    }

    private static boolean isSurface(Material m) {
        return !m.isAir() && (m.isSolid() || m == Material.WATER || m == Material.LAVA);
    }

    private String observe(JsonValue input) throws Exception {
        int r = Math.max(MIN_OBSERVE_RADIUS, Math.min(MAX_OBSERVE_RADIUS,
                intField(input, "radius", manager.observeRadius())));
        Observation obs = Sync.call(plugin, () -> capture(r));
        if (obs == null) {
            return "ERROR: the bot entity no longer exists.";
        }
        return render(obs, r);
    }

    /** Server thread: gather everything observe() needs without doing any analysis. */
    private Observation capture(int r) {
        LivingEntity bot = manager.getBot();
        if (bot == null) {
            return null;
        }
        Location loc = bot.getLocation();
        World w = loc.getWorld();
        int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();

        List<String> players = new ArrayList<>();
        for (Player p : w.getPlayers()) {
            double d = p.getLocation().distance(loc);
            if (d <= 96) {
                Location pl = p.getLocation();
                players.add(p.getName() + " at x=" + pl.getBlockX() + " y=" + pl.getBlockY()
                        + " z=" + pl.getBlockZ() + " (" + (int) d + " blocks away)");
            }
        }

        int cx0 = (bx - r) >> 4, cx1 = (bx + r) >> 4;
        int cz0 = (bz - r) >> 4, cz1 = (bz + r) >> 4;
        ChunkSnapshot[][] chunks = new ChunkSnapshot[cx1 - cx0 + 1][cz1 - cz0 + 1];
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                chunks[cx - cx0][cz - cz0] = w.getChunkAt(cx, cz).getChunkSnapshot(true, false, false);
            }
        }
        return new Observation(w.getName(), bx, by, bz, w.getMinHeight(), w.getMaxHeight(),
                w.getTime() < 12300, w.hasStorm(), players, chunks, cx0, cz0);
    }

    /** Worker thread: turn the snapshot into the compact text the model reads. */
    private String render(Observation o, int r) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("You are at x=").append(o.bx()).append(" y=").append(o.by()).append(" z=").append(o.bz())
                .append(" in world '").append(o.world()).append("'.");
        sb.append("\nTime: ").append(o.day() ? "day" : "night").append(o.storm() ? ", raining" : ", clear");

        sb.append("\nNearby players:");
        if (o.players().isEmpty()) {
            sb.append(" none within 96 blocks");
        } else {
            for (String p : o.players()) {
                sb.append("\n- ").append(p);
            }
        }

        int lowest = Integer.MAX_VALUE, highest = Integer.MIN_VALUE;
        Map<String, Integer> surfaceCounts = new HashMap<>();
        StringBuilder rows = new StringBuilder();
        for (int dz = -r; dz <= r; dz++) {
            rows.append("\nz=").append(o.bz() + dz).append(": ");
            String prev = null;
            int run = 0;
            StringBuilder row = new StringBuilder();
            for (int dx = -r; dx <= r; dx++) {
                int x = o.bx() + dx, z = o.bz() + dz;
                int y = o.surfaceY(x, z);
                Material m = o.typeAt(x, y, z);
                lowest = Math.min(lowest, y);
                highest = Math.max(highest, y);
                surfaceCounts.merge(m.name(), 1, Integer::sum);
                String key = m.name() + "@" + y;
                if (key.equals(prev)) {
                    run++;
                } else {
                    appendRun(row, prev, run);
                    prev = key;
                    run = 1;
                }
            }
            appendRun(row, prev, run);
            rows.append(row);
        }
        String commonSurface = surfaceCounts.entrySet().stream()
                .max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("?");
        sb.append("\n\nTerrain within ").append(r).append(" blocks: surface Y ranges ").append(lowest)
                .append("..").append(highest).append(", most common surface block ").append(commonSurface).append('.');
        sb.append("\nHeightmap, columns x=").append(o.bx() - r).append("..").append(o.bx() + r)
                .append(", each row lists MATERIAL@surfaceY xN for N consecutive columns (west to east):")
                .append(rows);

        // Notable (non-terrain) blocks, aggregated per material with a bounding box.
        int yLo = Math.max(o.minY(), o.by() - 6), yHi = Math.min(o.maxY() - 1, o.by() + 48);
        Map<Material, int[]> groups = new LinkedHashMap<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int x = o.bx() + dx, z = o.bz() + dz;
                for (int y = yLo; y <= yHi; y++) {
                    Material m = o.typeAt(x, y, z);
                    if (m.isAir() || isNaturalTerrain(m)) {
                        continue;
                    }
                    int[] g = groups.get(m);
                    if (g == null) {
                        groups.put(m, new int[] {1, x, x, y, y, z, z});
                    } else {
                        g[0]++;
                        g[1] = Math.min(g[1], x);
                        g[2] = Math.max(g[2], x);
                        g[3] = Math.min(g[3], y);
                        g[4] = Math.max(g[4], y);
                        g[5] = Math.min(g[5], z);
                        g[6] = Math.max(g[6], z);
                    }
                }
            }
        }
        sb.append("\n\nNotable non-terrain blocks within ").append(r).append(" blocks horizontally, y=")
                .append(yLo).append("..").append(yHi).append(" (existing builds), grouped by material:");
        if (groups.isEmpty()) {
            sb.append(" none");
        } else {
            List<Map.Entry<Material, int[]>> sorted = new ArrayList<>(groups.entrySet());
            sorted.sort(Comparator.comparingInt((Map.Entry<Material, int[]> e) -> e.getValue()[0]).reversed());
            int listed = 0;
            for (Map.Entry<Material, int[]> e : sorted) {
                if (listed++ >= MAX_LISTED_GROUPS) {
                    sb.append("\n(").append(sorted.size() - MAX_LISTED_GROUPS).append(" more materials not listed)");
                    break;
                }
                int[] g = e.getValue();
                sb.append("\n- ").append(e.getKey().name()).append(" x").append(g[0])
                        .append(" in x=").append(g[1]).append("..").append(g[2])
                        .append(" y=").append(g[3]).append("..").append(g[4])
                        .append(" z=").append(g[5]).append("..").append(g[6]);
            }
        }

        sb.append("\nUse inspect_region to see their exact layout.");
        sb.append("\n\nBlock budget remaining for this task: ").append(budgetRemaining());
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // inspect_region
    // ------------------------------------------------------------------

    private static final String GRID_SYMBOLS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    /** States worth showing the model; joins between fences, panes and walls are handled for it. */
    private static final Set<String> SHOWN_STATES = Set.of("facing", "axis", "half", "type", "shape", "part",
            "hinge", "open", "rotation", "face", "hanging", "layers", "lit");

    private String inspectRegion(JsonValue input) throws Exception {
        int[] a = parseCoords(field(input, "from"));
        int[] b = parseCoords(field(input, "to"));
        if (a == null || b == null) {
            return "ERROR: 'from' and 'to' must be \"x,y,z\" with integer coordinates.";
        }
        int x1 = Math.min(a[0], b[0]), x2 = Math.max(a[0], b[0]);
        int z1 = Math.min(a[2], b[2]), z2 = Math.max(a[2], b[2]);
        long sx = x2 - (long) x1 + 1, sz = z2 - (long) z1 + 1;
        long sy = Math.abs(a[1] - (long) b[1]) + 1;
        if (sx > MAX_INSPECT_SIDE || sy > MAX_INSPECT_SIDE || sz > MAX_INSPECT_SIDE
                || sx * sy * sz > MAX_INSPECT_VOLUME) {
            return "ERROR: region " + sx + "x" + sy + "x" + sz + " is too large to inspect in one call (max "
                    + MAX_INSPECT_VOLUME + " blocks, " + MAX_INSPECT_SIDE + " per side). Inspect a smaller part.";
        }

        List<String> problem = new ArrayList<>();
        int[] yRange = new int[2];
        String[] cells = Sync.call(plugin, () -> {
            LivingEntity bot = manager.getBot();
            if (bot == null) {
                problem.add("ERROR: the bot entity no longer exists.");
                return null;
            }
            Location loc = bot.getLocation();
            World w = loc.getWorld();
            int far = Math.max(Math.max(Math.abs(x1 - loc.getBlockX()), Math.abs(x2 - loc.getBlockX())),
                    Math.max(Math.abs(z1 - loc.getBlockZ()), Math.abs(z2 - loc.getBlockZ())));
            if (far > MAX_MOVE_DISTANCE) {
                problem.add("ERROR: that region is " + far + " blocks away; move_to closer first.");
                return null;
            }
            yRange[0] = Math.max(w.getMinHeight(), Math.min(a[1], b[1]));
            yRange[1] = Math.min(w.getMaxHeight() - 1, Math.max(a[1], b[1]));
            if (yRange[0] > yRange[1]) {
                problem.add("ERROR: that region is outside the world's height limits.");
                return null;
            }
            String[] out = new String[(int) (sx * sz) * (yRange[1] - yRange[0] + 1)];
            int i = 0;
            for (int y = yRange[0]; y <= yRange[1]; y++) {
                for (int z = z1; z <= z2; z++) {
                    for (int x = x1; x <= x2; x++) {
                        Block block = w.getBlockAt(x, y, z);
                        out[i++] = block.getType().isAir() ? null : block.getBlockData().getAsString();
                    }
                }
            }
            return out;
        });
        return cells == null ? problem.get(0) : renderLayers(cells, x1, x2, yRange[0], yRange[1], z1, z2);
    }

    /** Worker thread: one grid per layer, with runs of identical layers written once. */
    private static String renderLayers(String[] cells, int x1, int x2, int y1, int y2, int z1, int z2) {
        Map<String, Character> legend = new LinkedHashMap<>();
        StringBuilder layers = new StringBuilder();
        String previous = null;
        int firstSame = y1;
        int i = 0;
        for (int y = y1; y <= y2; y++) {
            StringBuilder grid = new StringBuilder();
            boolean empty = true;
            for (int z = z1; z <= z2; z++) {
                grid.append("\nz=").append(z).append(' ');
                for (int x = x1; x <= x2; x++) {
                    String cell = cells[i++];
                    if (cell == null) {
                        grid.append('.');
                        continue;
                    }
                    empty = false;
                    String name = shortState(cell);
                    Character symbol = legend.get(name);
                    if (symbol == null) {
                        symbol = legend.size() < GRID_SYMBOLS.length() ? GRID_SYMBOLS.charAt(legend.size()) : '?';
                        if (symbol != '?') {
                            legend.put(name, symbol);
                        }
                    }
                    grid.append(symbol);
                }
            }
            String layer = empty ? " empty" : grid.toString();
            if (!layer.equals(previous)) {
                appendLayer(layers, previous, firstSame, y - 1);
                previous = layer;
                firstSame = y;
            }
        }
        appendLayer(layers, previous, firstSame, y2);

        StringBuilder sb = new StringBuilder("Columns run west to east, x=").append(x1).append("..").append(x2)
                .append("; rows run north to south. '.' is air");
        sb.append(legend.size() == GRID_SYMBOLS.length() ? ", '?' is a block beyond the legend.\nLegend:" : ".\nLegend:");
        legend.forEach((name, symbol) -> sb.append(' ').append(symbol).append('=').append(name).append(';'));
        return sb.append(layers).toString();
    }

    private static void appendLayer(StringBuilder sb, String layer, int from, int to) {
        if (layer != null) {
            sb.append("\ny=").append(from);
            if (to > from) {
                sb.append("..").append(to).append(" (each)");
            }
            sb.append(':').append(layer);
        }
    }

    /** "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,...]" becomes "OAK_STAIRS[facing=east,half=bottom]". */
    private static String shortState(String full) {
        int bracket = full.indexOf('[');
        String name = (bracket < 0 ? full : full.substring(0, bracket));
        name = name.substring(name.indexOf(':') + 1).toUpperCase(Locale.ROOT);
        if (bracket < 0) {
            return name;
        }
        StringBuilder states = new StringBuilder();
        for (String pair : full.substring(bracket + 1, full.length() - 1).split(",")) {
            String key = pair.substring(0, pair.indexOf('='));
            if (SHOWN_STATES.contains(key) && !pair.equals("shape=straight") && !pair.equals("open=false")) {
                states.append(states.isEmpty() ? "" : ",").append(pair);
            }
        }
        return states.isEmpty() ? name : name + "[" + states + "]";
    }

    private static void appendRun(StringBuilder row, String key, int run) {
        if (key == null || run == 0) {
            return;
        }
        if (row.length() > 0) {
            row.append(", ");
        }
        row.append(key).append(" x").append(run);
    }

    private static final Set<String> NATURAL_EXACT = Set.of(
            "GRASS_BLOCK", "DIRT", "COARSE_DIRT", "ROOTED_DIRT", "PODZOL", "MYCELIUM", "MUD",
            "STONE", "DEEPSLATE", "TUFF", "ANDESITE", "DIORITE", "GRANITE", "CALCITE",
            "DRIPSTONE_BLOCK", "POINTED_DRIPSTONE", "SAND", "RED_SAND", "SANDSTONE", "RED_SANDSTONE",
            "GRAVEL", "CLAY", "WATER", "LAVA", "SNOW", "SNOW_BLOCK", "POWDER_SNOW", "ICE",
            "PACKED_ICE", "BLUE_ICE", "BEDROCK", "OBSIDIAN", "NETHERRACK", "END_STONE",
            "MOSS_BLOCK", "MOSS_CARPET", "VINE", "GLOW_LICHEN", "LILY_PAD", "SUGAR_CANE",
            "CACTUS", "BAMBOO", "BAMBOO_SAPLING", "PUMPKIN", "MELON", "KELP", "KELP_PLANT",
            "SEAGRASS", "TALL_SEAGRASS", "DEAD_BUSH", "FERN", "LARGE_FERN",
            "DANDELION", "POPPY", "AZURE_BLUET", "OXEYE_DAISY", "CORNFLOWER", "SUNFLOWER",
            "LILAC", "PEONY", "ROSE_BUSH", "LILY_OF_THE_VALLEY", "BLUE_ORCHID", "ALLIUM",
            "BROWN_MUSHROOM", "RED_MUSHROOM", "SWEET_BERRY_BUSH", "COCOA", "SPORE_BLOSSOM",
            "BIG_DRIPLEAF", "SMALL_DRIPLEAF", "HANGING_ROOTS", "MANGROVE_ROOTS", "MUDDY_MANGROVE_ROOTS",
            "PINK_PETALS", "WILDFLOWERS", "LEAF_LITTER", "BUSH", "FIREFLY_BUSH", "CACTUS_FLOWER",
            "SHORT_DRY_GRASS", "TALL_DRY_GRASS", "TORCHFLOWER", "PITCHER_PLANT");

    /** Shaped or worked blocks, which only builds (or generated structures) contain. */
    private static final Pattern CRAFTED = Pattern.compile(
            "BRICK|TILES|STAIRS|SLAB|_WALL|MOSSY_|POLISHED_|CHISELED_|CUT_|BLOCK_OF_|_PILLAR");

    /** Name-pattern classification so renamed/added blocks across versions do not need code changes. */
    private static boolean isNaturalTerrain(Material m) {
        String n = m.name();
        if (CRAFTED.matcher(n).find()) {
            return false;
        }
        // Logs are listed even though trees have them: many builds use them for frames and walls.
        return NATURAL_EXACT.contains(n)
                || n.endsWith("_LEAVES") || n.endsWith("_SAPLING")
                || n.endsWith("_ORE") || n.endsWith("_TULIP") || n.contains("GRASS")
                || n.contains("AZALEA") || n.contains("CORAL") || n.endsWith("_ROOTS")
                || n.startsWith("CAVE_") || n.contains("AMETHYST") || n.contains("MOSS")
                || n.contains("EYEBLOSSOM") || n.contains("RESIN") || n.contains("SULFUR")
                || n.endsWith("_SHRUB") || n.contains("SHELF_MUSHROOM");
    }

    // ------------------------------------------------------------------
    // move_to
    // ------------------------------------------------------------------

    private String moveTo(JsonValue input) throws Exception {
        int[] target = parseCoords(field(input, "to"));
        if (target == null) {
            return "ERROR: 'to' must be \"x,y,z\" with integer coordinates.";
        }
        CompletableFuture<String> done = new CompletableFuture<>();
        Sync.run(plugin, () -> {
            LivingEntity bot = manager.getBot();
            if (bot == null) {
                done.complete("ERROR: the bot entity no longer exists.");
                return;
            }
            Location cur = bot.getLocation();
            World w = cur.getWorld();
            Location dest = new Location(w, target[0] + 0.5, target[1], target[2] + 0.5);
            if (cur.distance(dest) > MAX_MOVE_DISTANCE) {
                done.complete("ERROR: target is " + (int) cur.distance(dest) + " blocks away; maximum move distance is "
                        + MAX_MOVE_DISTANCE + ". Move in shorter hops.");
                return;
            }
            int[] ticks = {0};
            Bukkit.getScheduler().runTaskTimer(plugin, task -> {
                LivingEntity b = manager.getBot();
                if (b == null) {
                    done.complete("ERROR: the bot entity disappeared while moving.");
                    task.cancel();
                    return;
                }
                Location now = b.getLocation();
                Vector delta = dest.toVector().subtract(now.toVector());
                double dist = delta.length();
                if (dist < 0.7 || ticks[0]++ > 400) {
                    b.teleport(dest);
                    done.complete("Arrived at x=" + target[0] + " y=" + target[1] + " z=" + target[2] + ".");
                    task.cancel();
                    return;
                }
                Vector step = delta.normalize().multiply(Math.min(0.6, dist));
                Location next = now.clone().add(step);
                next.setDirection(delta);
                b.teleport(next);
            }, 0L, 1L);
        });
        return done.get(30, TimeUnit.SECONDS);
    }

    // ------------------------------------------------------------------
    // place_blocks / fill_region / break_blocks
    // ------------------------------------------------------------------

    /** A requested edit before validation. {@code material == null} means "set to air". */
    private record RawEdit(int x, int y, int z, Material material, String state) {}

    /** A parsed "MATERIAL" or "MATERIAL[state=value,...]" specification. */
    private record MaterialSpec(Material material, String state) {}

    private static MaterialSpec parseMaterial(String spec, List<String> errors) {
        if (spec == null || spec.isBlank()) {
            addError(errors, "missing material");
            return null;
        }
        String s = spec.trim();
        String name = s, state = null;
        int bracket = s.indexOf('[');
        if (bracket >= 0) {
            name = s.substring(0, bracket).trim();
            state = s.substring(bracket).trim();
        }
        Material mat = Material.matchMaterial(name);
        if (mat == null || !mat.isBlock()) {
            addError(errors, "unknown/unplaceable material: " + name);
            return null;
        }
        return new MaterialSpec(mat, state);
    }

    private String placeBlocks(JsonValue input) throws Exception {
        List<Object> entries = arrayField(input, "blocks");
        if (entries.isEmpty()) {
            return "ERROR: 'blocks' must be a non-empty array of \"x,y,z,MATERIAL\" strings.";
        }
        List<RawEdit> edits = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (Object v : entries) {
            if (!(v instanceof String s)) {
                addError(errors, "non-string entry");
                continue;
            }
            // Split off a trailing [state] group first so its commas do not confuse the split.
            String head = s, state = null;
            int bracket = s.indexOf('[');
            if (bracket >= 0) {
                head = s.substring(0, bracket);
                state = s.substring(bracket).trim();
            }
            String[] parts = head.trim().split("[,\\s]+");
            if (parts.length != 4) {
                addError(errors, "bad format: " + s);
                continue;
            }
            MaterialSpec spec = parseMaterial(parts[3] + (state == null ? "" : state), errors);
            if (spec == null) {
                continue;
            }
            try {
                edits.add(new RawEdit(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                        Integer.parseInt(parts[2]), spec.material(), spec.state()));
            } catch (NumberFormatException e) {
                addError(errors, "bad coordinates: " + s);
            }
        }
        return applyEdits(edits, errors, "Placed", Sound.BLOCK_STONE_PLACE);
    }

    private String fillRegion(JsonValue input) throws Exception {
        int[] a = parseCoords(field(input, "from"));
        int[] b = parseCoords(field(input, "to"));
        if (a == null || b == null) {
            return "ERROR: 'from' and 'to' must be \"x,y,z\" with integer coordinates.";
        }
        List<String> errors = new ArrayList<>();
        MaterialSpec spec = parseMaterial(field(input, "material"), errors);
        if (spec == null) {
            return "ERROR: " + String.join("; ", errors);
        }
        boolean hollow = boolField(input, "hollow", false);
        Material material = spec.material().isAir() ? null : spec.material();
        if (material == null && !manager.allowBreaking()) {
            return "ERROR: clearing blocks is disabled by the server configuration.";
        }

        int x1 = Math.min(a[0], b[0]), x2 = Math.max(a[0], b[0]);
        int y1 = Math.min(a[1], b[1]), y2 = Math.max(a[1], b[1]);
        int z1 = Math.min(a[2], b[2]), z2 = Math.max(a[2], b[2]);
        long sx = x2 - x1 + 1L, sy = y2 - y1 + 1L, sz = z2 - z1 + 1L;
        long span = 2L * manager.maxBuildRadius() + 1;
        if (sx > span || sy > span || sz > span || sx * sy * sz > MAX_FILL_ITERATIONS) {
            return "ERROR: region " + sx + "x" + sy + "x" + sz + " is far larger than the build radius allows.";
        }
        long volume = hollow
                ? sx * sy * sz - Math.max(0, sx - 2) * Math.max(0, sy - 2) * Math.max(0, sz - 2)
                : sx * sy * sz;
        int remaining = budgetRemaining();
        if (volume > remaining) {
            return "ERROR: this region needs up to " + volume + " blocks but only " + remaining
                    + " remain in the block budget. Use a smaller region, hollow=true, or split the build.";
        }

        // Bottom-up, so a paced fill visibly grows out of the ground.
        List<RawEdit> edits = new ArrayList<>((int) volume);
        for (int y = y1; y <= y2; y++) {
            for (int z = z1; z <= z2; z++) {
                for (int x = x1; x <= x2; x++) {
                    if (hollow && x != x1 && x != x2 && y != y1 && y != y2 && z != z1 && z != z2) {
                        continue;
                    }
                    edits.add(new RawEdit(x, y, z, material, spec.state()));
                }
            }
        }
        return applyEdits(edits, errors, material == null ? "Cleared" : "Filled",
                material == null ? Sound.BLOCK_STONE_BREAK : Sound.BLOCK_STONE_PLACE);
    }

    private String breakBlocks(JsonValue input) throws Exception {
        if (!manager.allowBreaking()) {
            return "ERROR: breaking blocks is disabled by the server configuration.";
        }
        List<Object> entries = arrayField(input, "blocks");
        if (entries.isEmpty()) {
            return "ERROR: 'blocks' must be a non-empty array of \"x,y,z\" strings.";
        }
        List<RawEdit> edits = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (Object v : entries) {
            int[] c = parseCoords(v instanceof String s ? s : null);
            if (c == null) {
                addError(errors, "bad entry (expected \"x,y,z\")");
            } else {
                edits.add(new RawEdit(c[0], c[1], c[2], null, null));
            }
        }
        return applyEdits(edits, errors, "Broke", Sound.BLOCK_STONE_BREAK);
    }

    /**
     * Validates the edits against world bounds, build radius and budget on the server
     * thread, hands them to the paced {@link BlockEditor}, and waits (off the server
     * thread) for the batch to finish.
     */
    private String applyEdits(List<RawEdit> raw, List<String> errors, String verb, Sound sound) throws Exception {
        if (raw.isEmpty()) {
            return "ERROR: nothing to do. Issues: " + String.join("; ", errors) + ".";
        }
        int[] submitted = {0};
        List<Block> unsupported = new ArrayList<>();
        CompletableFuture<Integer> pending = Sync.call(plugin, () -> {
            LivingEntity bot = manager.getBot();
            if (bot == null) {
                return null;
            }
            Location loc = bot.getLocation();
            World w = loc.getWorld();
            double radiusSq = (double) manager.maxBuildRadius() * manager.maxBuildRadius();
            int remaining = budgetRemaining();
            List<BlockEditor.Edit> edits = new ArrayList<>(Math.min(raw.size(), remaining));
            int overBudget = 0;
            BlockData air = null;
            for (RawEdit e : raw) {
                if (edits.size() >= remaining) {
                    overBudget++;
                    continue;
                }
                if (e.y() < w.getMinHeight() || e.y() >= w.getMaxHeight()) {
                    addError(errors, "y out of world bounds: " + e.y());
                    continue;
                }
                if (loc.distanceSquared(new Location(w, e.x(), e.y(), e.z())) > radiusSq) {
                    addError(errors, "out of build radius: " + e.x() + "," + e.y() + "," + e.z());
                    continue;
                }
                BlockData data;
                if (e.material() == null) {
                    Material current = w.getBlockAt(e.x(), e.y(), e.z()).getType();
                    if (current == Material.BEDROCK || current.isAir()) {
                        continue;
                    }
                    if (air == null) {
                        air = Material.AIR.createBlockData();
                    }
                    data = air;
                } else {
                    try {
                        data = e.state() == null ? e.material().createBlockData() : e.material().createBlockData(e.state());
                    } catch (IllegalArgumentException ex) {
                        addError(errors, "bad block state " + e.state() + " for " + e.material().name());
                        continue;
                    }
                }
                edits.add(new BlockEditor.Edit(e.x(), e.y(), e.z(), data));
            }
            if (overBudget > 0) {
                addError(errors, overBudget + " blocks skipped because the block budget for this task is exhausted");
            }
            submitted[0] = edits.size();
            return editor.apply(w, edits, manager.blocksPerTick(), manager.undoEnabled() ? journal : null,
                    unsupported, loc, sound);
        });
        if (pending == null) {
            return "ERROR: the bot entity no longer exists.";
        }
        int changed = pending.get(120, TimeUnit.SECONDS);
        blockBudgetUsed.addAndGet(changed);
        if (changed > 0) {
            announced = false;
        }
        return summary(verb, changed, submitted[0] - changed, errors) + unsupportedNote(unsupported);
    }

    /** Off the server thread, so it reads only the coordinates of the blocks. */
    private static String unsupportedNote(List<Block> blocks) {
        if (blocks.isEmpty()) {
            return "";
        }
        String where = blocks.stream().limit(8)
                .map(b -> b.getX() + "," + b.getY() + "," + b.getZ())
                .collect(Collectors.joining("; "));
        return " WARNING: " + blocks.size() + " block(s) here or next to these have nothing to hold them and will "
                + "drop off (for example ladders, torches, doors or plants), at " + where
                + (blocks.size() > 8 ? "; ..." : "") + ". Add the missing support or move them, unless you are about to.";
    }

    // ------------------------------------------------------------------
    // say
    // ------------------------------------------------------------------

    private String say(JsonValue input) {
        String message = field(input, "message");
        if (message == null || message.isBlank()) {
            return "ERROR: 'message' is required.";
        }
        manager.botSay(message);
        announced = true;
        return "Said it in chat.";
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private String summary(String verb, int changed, int unchanged, List<String> errors) {
        StringBuilder sb = new StringBuilder(verb).append(" ").append(changed).append(" blocks");
        if (unchanged > 0) {
            sb.append(" (").append(unchanged).append(" already as requested)");
        }
        sb.append('.');
        if (!errors.isEmpty()) {
            sb.append(" Issues: ").append(String.join("; ", errors)).append('.');
        }
        sb.append(" Block budget remaining: ").append(budgetRemaining()).append('.');
        return sb.toString();
    }

    private static void addError(List<String> errors, String error) {
        if (errors.size() < 6) {
            errors.add(error);
        }
    }

    private static Map<String, Object> asMap(JsonValue input) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = input.convert(Map.class);
            return map == null ? Map.of() : map;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String field(JsonValue input, String name) {
        Object v = asMap(input).get(name);
        return v instanceof String s ? s : null;
    }

    private static int intField(JsonValue input, String name, int fallback) {
        Object v = asMap(input).get(name);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return fallback;
    }

    private static boolean boolField(JsonValue input, String name, boolean fallback) {
        Object v = asMap(input).get(name);
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return s.trim().toLowerCase(Locale.ROOT).equals("true");
        }
        return fallback;
    }

    private static List<Object> arrayField(JsonValue input, String name) {
        Object v = asMap(input).get(name);
        return v instanceof List<?> list ? new ArrayList<>(list) : List.of();
    }

    private static int[] parseCoords(String s) {
        if (s == null) {
            return null;
        }
        String[] parts = s.trim().split("[,\\s]+");
        if (parts.length != 3) {
            return null;
        }
        try {
            return new int[] {Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2])};
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
