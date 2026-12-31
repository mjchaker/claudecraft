# ClaudeCraft architecture

## Overview

```
Player chat / commands
        │
        ▼
┌─────────────────────────────  Spigot main thread  ─────────────────────────────┐
│  ChatListener (@claude ...)   AskCommand (/ask)   BotCommand (/bot ...)        │
│         │                           │                     │   ClaudeCraftCommand│
│         └────────────┬──────────────┘                     ▼   (/claudecraft)   │
│                      ▼                              BotManager                 │
│                 ChatService                 (entity + task lifecycle + undo)   │
└──────────────────────│──────────────────────────────────────│──────────────────┘
                       │  submit (virtual thread)             │  submit (virtual thread)
                       ▼                                      ▼
              ┌─ worker thread ─┐                    ┌─ worker thread ──────────┐
              │  Messages API   │                    │  BotAgent loop:          │
              │  (per-player    │                    │  create → tool_use →     │
              │   history)      │                    │  execute → results →     │
              └────────┬────────┘                    │  ... until end_turn      │
                       │                             └──────────┬───────────────┘
                       ▼                                        │ Sync.call / futures
                 reply to chat                                  ▼
                                                 ┌── Spigot main thread ──────────┐
                                                 │ BotTools: chunk snapshots,     │
                                                 │ validation, move_to, say       │
                                                 │ BlockEditor: N blocks per tick │
                                                 │ + undo journal                 │
                                                 └────────────────────────────────┘
```

Two independent features share one Anthropic client (`LlmService`, official Java SDK):

1. **Chat bridge** — `ChatService` keeps a bounded per-player history with a per-player
   cooldown, an in-flight guard (one pending question per player), and idle expiry
   (`chat.history-ttl-minutes`, swept every five minutes). Replies are delivered on the main
   thread, to the asker or broadcast (config `chat.broadcast`). `/ask clear` forgets a
   conversation.

2. **Builder bot** — `BotManager` owns a single named, invulnerable, AI-disabled living
   entity (config `bot.entity-type`), at most one running `BotAgent` task, and the undo
   journal of the last finished task.

`LlmService` resolves the model and effort per feature (`chat.model`/`bot.model`,
`chat.effort`/`bot.effort`), builds the prompt-cache marker (`api.cache-ttl`), and keeps
running token counters that `/claudecraft stats` prints. `/claudecraft reload` re-reads the
config and swaps in a fresh `LlmService`; running tasks keep the client they started with.

## The agent loop (`BotAgent`)

Standard Messages API tool-use loop, one task per `/bot task`:

1. Seed message: the requesting player (with their position) + task text, instruction to
   observe first.
2. `messages.create` with the 7 tool definitions, adaptive thinking, config'd effort, and
   the config'd system prompt.
3. For each content block in the response:
   - `text` → broadcast as bot narration (config `bot.narrate`)
   - `thinking` / `redacted_thinking` → echoed back verbatim in the assistant turn
     (required by the API for thinking + tool use)
   - `tool_use` → executed via `BotTools`, result queued as a `tool_result` block
     (`is_error` set when the tool reported an `ERROR:`)
4. Append assistant echo + tool results; repeat until `stop_reason != tool_use`,
   cancellation (`/bot stop`), or the iteration cap (`bot.max-iterations`). `refusal`
   stops are reported in chat. A `max_tokens` stop drops the unfinished reply and asks for a
   smaller step, at most twice per task.

Failures anywhere are caught as `Throwable`, logged, and reported in chat. Every task logs
one summary line: steps, wall time, input/cached/output tokens.

### Prompt caching

The transcript is append-only, which makes it a perfect prefix for the API's prompt cache:

- A fixed `cache_control` breakpoint sits on the system prompt block. Because the request
  is rendered `tools → system → messages`, that breakpoint also covers the tool definitions.
- A moving breakpoint sits on the last block of the newest tool-result message. Each request
  re-encodes the *previous* tool results without a marker, so there are never more than two
  markers (the API allows four). Each turn therefore reads the whole previous prefix from
  cache and pays full price only for the newest assistant turn + tool results.

## The bot's tools ("skills")

| Tool | Input | Notes |
|---|---|---|
| `observe` | `radius?` (4..24) | Position, time/weather, players ≤96 blocks, surface Y range, terrain heightmap (run-length encoded `MATERIAL@y xN`), notable non-terrain blocks grouped by material with count + bounding box (≤40 groups), remaining block budget |
| `move_to` | `to: "x,y,z"` | Animated 0.6-blocks/tick teleport steps; ≤128 blocks per hop |
| `fill_region` | `from`, `to`, `material`, `hollow?` | Cuboid fill (bottom-up); hollow = six-face shell; `AIR` clears; validated against radius + budget before anything is queued |
| `place_blocks` | `blocks: ["x,y,z,MATERIAL[state]", ...]` | Validates material/state, world bounds, build radius, budget |
| `inspect_region` | `from`, `to` | One character grid per Y layer plus a legend with direction/shape states; identical layers are collapsed; ≤12,000 blocks and ≤64 per side |
| `break_blocks` | `blocks: ["x,y,z", ...]` | Same rails; bedrock excluded; can be disabled (`bot.allow-breaking`) |
| `say` | `message` | Broadcasts as `<BotName>` |

Design choices:

- **String-encoded coordinates** (`"x,y,z,MATERIAL"`) keep schemas trivial, parsing robust,
  and token usage low compared to nested object arrays. A trailing `[state=value,...]` group
  is split off before the comma split, so block states with commas work.
- **`fill_region` as a primitive.** Listing a 10×5×10 wall block-by-block costs the model
  ~500 lines of output; one `fill_region` call costs one. The tool is the higher-order
  abstraction over `place_blocks`: the model composes cuboids, the plugin expands them.
- **Joins are computed, not simulated.** Blocks are written with physics off, so nothing falls
  or pops off mid-build, which also skips the shape updates that join fences, panes, walls,
  gates and stair corners. `BlockConnector` applies the vanilla joining rules after each batch.
  The same pass warns the model about blocks the game would drop, such as an unbacked ladder.
- **Chat text is cleaned in code** (`util/ChatText`), because the model still uses markdown now
  and then when told not to. Closing text after a `say()` announcement is dropped as a repeat.
- **Blocks already in the requested state are skipped** and do not count against the budget,
  so re-running a fill to "fix" a wall is nearly free.
- **Run-length-encoded heightmap + grouped notable blocks** give the model a compact picture
  (~1–2K tokens) instead of a raw block dump. Grouping matters most *after* the bot has
  built something: 400 planks become one line instead of 150 lines plus "250 more".
- **Absolute world coordinates everywhere** — the system prompt teaches the convention once
  (`surfaceY + 1` to stand on ground) and every tool uses it consistently.

## Duels (`duel/`)

`/duel <easy|normal|hard>` starts a fight between the player who typed it and the bot. The bot
fights with a separate, non-persistent `MANNEQUIN` body, so the builder is not disturbed.

- **Fighting is local.** `Fighter` steers and swings once per tick on the main thread. An API reply
  takes seconds, far longer than a swing, so nothing in a tick waits for one.
- **Claude picks tactics.** `DuelCoach` sends the state of the fight at the start and every
  `duel.tactics-seconds`, and gets back a `Tactic` and a chat line. Requests are capped by
  `duel.max-calls`. If one fails, or `duel.claude-tactics` is off, tactics are random.
- **Nobody dies.** The blow that would kill either side is cancelled and ends the duel. The player's
  health and food return to their pre-duel values. Damage from anything else can still kill.
- **Damage ignores world difficulty.** `Fighter` undoes the scaling so only the duel level matters.
- **Ends on** a win, `/duel stop`, quitting, leaving the area or world, the time limit, or shutdown.

Spigot and Paper have different `Mannequin` description methods, so that one call is reflective.

## Threading model

- The Bukkit API is not thread-safe: every world read/write goes through
  `Sync.call(plugin, callable)` → `callSyncMethod` with a 15s timeout, or a future completed
  by a scheduler task.
- **`observe` splits capture from computation.** The main thread only takes
  `ChunkSnapshot`s of the chunks covering the observed square (an immutable copy of each
  chunk's block data, with its heightmap) and lists nearby players. The heightmap walk,
  surface detection and the 8k-block notable scan then run on the worker thread over the
  snapshot, so a large-radius observe costs the tick loop a few snapshot copies rather than
  thousands of block lookups.
- **`BlockEditor` paces writes.** Validated edits are applied by a repeating task at
  `bot.blocks-per-tick` blocks per tick (default 100 → a 1000-block build takes half a
  second) with physics off, recording each block's previous `BlockData` in the task's undo
  journal. The worker thread awaits the batch's `CompletableFuture` off the main thread.
- LLM requests never run on the main thread; the server tick loop is unaffected by API
  latency. The executor is one virtual thread per request, so chat replies never queue
  behind a multi-minute bot task and blocked HTTP calls hold no platform threads.
- `move_to` bridges the two worlds with a `CompletableFuture` completed by a per-tick task.

## Safety rails

All enforced in `BotTools`/`BotManager`, configured in `config.yml`:

- Joining touch-ups (below) are journaled for undo but do not count against the block budget
- `bot.max-blocks-per-task` — combined place+fill+break budget of *changed* blocks, reset per task
- `bot.max-build-radius` — sphere around the bot entity for any world edit
- `bot.max-iterations` — hard cap on agent loop turns
- `bot.allow-breaking` — disable `break_blocks` (and `fill_region` with `AIR`) entirely
- `bot.blocks-per-tick` — bound on per-tick world mutation
- `bot.undo` — keep the journal so `/bot undo` can revert the last task
- `chat.cooldown-seconds`, `claudecraft.bypass-cooldown` — chat rate limiting
- Permissions: `claudecraft.ask` (default all), `claudecraft.bot` / `claudecraft.admin`
  (default op)

## Shading

The Anthropic Java SDK and its dependency tree are bundled into the plugin jar.
Java-only deps (Jackson + classmate, OkHttp, Okio, slf4j, victools, swagger annotations,
standardwebhooks) are relocated under `dev.claudecraft.libs.*` to avoid conflicts with
other plugins. `com.anthropic` and `kotlin` are **not** relocated — kotlin-reflect
metadata embeds original class names and breaks under relocation (see CLAUDE.md).
Annotation-only artifacts the server already ships (`org.jetbrains:annotations`,
error-prone annotations) are excluded from the jar.
