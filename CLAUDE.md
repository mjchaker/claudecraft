# ClaudeCraft — development notes

Spigot 26.x plugin bridging Minecraft to the Anthropic API: in-game chat with Claude
(`/ask`, `@claude` trigger) plus an agentic builder bot (`/bot task ...`) that observes the
world and builds via a tool-use loop. See `docs/architecture.md` for the full design.

## Build

```sh
mvn package        # requires JDK 25; output: target/ClaudeCraft-<version>.jar (shaded)
```

Targets `org.spigotmc:spigot-api:26.4.1-R0.1-SNAPSHOT` (`plugin.yml` `api-version: '26.4.1'`).
Minecraft 26.1+ requires Java 25, so `maven.compiler.release` is 25.

If the Spigot/Paper Maven repositories are unreachable (some sandboxes block them), the
sources can still be type-checked by compiling them with `javac` against hand-written
signature stubs of the Bukkit classes used plus the real Anthropic SDK jars from Maven
Central; the Bukkit API surface used here is small and stable. Paper's Bukkit sources are
readable at `raw.githubusercontent.com/PaperMC/Paper/main/paper-api/src/main/java/org/bukkit/`
for checking signatures.

## Critical constraints — do not "fix" these

- **Never relocate `com.anthropic` or `kotlin` in the maven-shade config.** Both are Kotlin
  and rely on kotlin-reflect metadata that embeds original class names; relocating either
  breaks the SDK at runtime with `ClassNotFoundException`/`ExceptionInInitializerError`.
  The other deps (Jackson, OkHttp, Okio, slf4j, victools, …) ARE relocated under
  `dev.claudecraft.libs.*`.
- **maven-shade-plugin must stay ≥ 3.6.2** — 3.6.0 cannot read Java 25 class files, and older ones fail on Jackson's Java-22
  multi-release class files.
- **All Bukkit/world access must run on the main server thread.** LLM calls run on the
  plugin's executor (`ClaudeCraftPlugin#executor()`, one virtual thread per request); world
  mutations go through `util/Sync.call(...)` / `Sync.run(...)` and the paced
  `bot/BlockEditor`. Never call Bukkit API directly from the agent loop. The one deliberate
  exception: `observe()` reads immutable `ChunkSnapshot`s off-thread after taking them on the
  main thread.
- **Catch `Throwable`, not `Exception`, in async entry points** (`BotAgent#run`,
  `ChatService#ask`). Shading/classloading failures surface as `Error`s and would otherwise
  vanish silently inside the executor.
- **The agent loop must echo `thinking` blocks (with signatures) back in the assistant turn**
  (`BotAgent`) — required by the API when adaptive thinking is combined with tool use. The
  transcript is append-only; never edit or drop earlier turns.
- **At most 4 `cache_control` breakpoints per request.** `BotAgent` uses two: one on the
  system prompt (covers the tool definitions that precede it) and a moving one on the newest
  tool-result message. Old tool results are re-encoded *without* a marker each request.
- **Narration comes from two places:** `text` blocks and, on current models, progress-update
  `thinking` blocks. The latter are empty unless `BotAgent` sends `display: "updates"` with
  its beta header (config `bot.progress-updates`).
- **Thinking config:** adaptive only (`ThinkingConfigAdaptive`); `budget_tokens` is rejected
  by current models. Effort goes through `OutputConfig.effort`, never a top-level field.
- **`org.bukkit.Sound` is an interface in 26.x**, not an enum: use static field access
  (`Sound.BLOCK_STONE_PLACE`), never `Sound.valueOf`/`values()`. `Material` and `EntityType`
  are still enums.
- **`AsyncPlayerChatEvent` is deprecated on Paper but is the only chat event in the Spigot
  API**; it is intentionally kept so the plugin loads on both Spigot and Paper.
- Avoid referencing `Material` constants that were renamed across versions (e.g. `GRASS` →
  `SHORT_GRASS`); `BotTools` uses name-pattern matching for terrain classification instead.

## Layout

- `src/main/java/dev/claudecraft/` — `ClaudeCraftPlugin` (entry, executor, reload),
  `LlmService` (API client, per-feature model/effort, cache marker, usage counters)
  - `chat/` — per-player conversations with cooldown + idle expiry (`ChatService`),
    `@claude` chat trigger (`ChatListener`)
  - `bot/` — `BotManager` (entity + task lifecycle + undo), `BotAgent` (tool-use loop),
    `BotTools` (observe / inspect_region / move_to / fill_region / place_blocks / break_blocks /
    say), `BlockEditor` (paced block writes + undo journal), `BlockConnector` (joins fences,
    panes, walls, gates and stair corners after a batch, matching the vanilla rules)
  - `duel/` — `DuelManager` (one duel at a time, rules, Claude requests), `Duel` (state),
    `Fighter` (per-tick movement and swings), `DuelCoach` (Claude picks a `Tactic` and a chat
    line). The fighting is local code; never wait on the API inside a duel tick
  - `command/` — `/ask`, `/bot`, `/duel`, `/claudecraft`
- `src/main/resources/config.yml` — defaults for models, effort, prompts, safety rails
  (block budget, build radius, iteration cap, blocks per tick, undo)
- `test-client/` — mineflayer headless-client E2E tests (`test.js` infra, `live-test.js` full,
  `duel-test.js` duels; free with `duel.claude-tactics: false`)

## Testing

There is no unit-test suite; verification is end-to-end against a local Paper server:

1. Create `test-server/` (gitignored) with a Paper 26.4.1 jar, `eula=true`,
   `online-mode=false`, and the built plugin in `plugins/`.
2. Provide a real key via `plugins/ClaudeCraft/config.yml` or `ANTHROPIC_API_KEY`.
3. `cd test-client && npm install && MC_VERSION=26.4.1 node live-test.js` — joins as "Tester"
   (needs op via server console for `/bot`), exercises chat, a build task, independent block
   verification, and `/bot undo`. If `minecraft-data` lacks 26.4.1, use ViaVersion on the
   server and `MC_VERSION=26.1`.

**`test-server/` is gitignored because it contains the API key — never commit it.**

## Config & models

Default model: `claude-opus-5-6` (config `model`; `chat.model` / `bot.model` override).
API key resolution: `api-key` in config.yml, falling back to the `ANTHROPIC_API_KEY` env var
of the server process. Chat uses short `max-tokens` and `effort: low`; the bot loop uses
adaptive thinking, `effort: high`, and a 64K `max-tokens`.
Bot replies are streamed (`LlmService#stream`). A reply cut off by `max_tokens` is dropped whole and
the bot is asked to continue in smaller steps, at most twice per task. `/claudecraft reload` rebuilds
the client from the config without a restart.
