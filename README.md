# ClaudeCraft

A Spigot plugin that connects your Minecraft server to Claude (Anthropic API):

- **In-game chat with Claude** — `/ask <question>` (aliases `/claude`, `/ai`), or just type
  `@claude <question>` in chat. Each player gets their own rolling conversation history
  (`/ask clear` forgets it).
- **An AI bot you can deploy into the world** — `/bot spawn` places a named bot entity next to
  you; `/bot task build a small oak cabin near me` starts an agentic loop in which Claude
  *observes* the terrain around the bot, plans, moves, fills regions, places/breaks blocks,
  and narrates its progress in chat until the job is done. `/bot undo` reverts everything the
  last task changed.

Targets **Minecraft 26.4.1** (Spigot/Paper, Java 25).

## How the bot "sees" and acts

The bot runs a tool-use loop against the Anthropic Messages API. Its skills (tools):

| Tool | What it does |
|---|---|
| `observe` | Position, time/weather, nearby players, a run-length-encoded terrain heightmap, and the notable non-terrain blocks nearby (existing builds) grouped by material with bounding boxes. Optional `radius`. |
| `move_to` | Walks/floats the bot to a coordinate (animated, tick-by-tick) |
| `fill_region` | Fills a box between two corners with one material (`hollow` for shells); one call for a whole floor, wall or roof |
| `place_blocks` | Places individual blocks (`"x,y,z,MATERIAL"` or `"x,y,z,OAK_STAIRS[facing=north]"`) for details |
| `inspect_region` | Shows every block in a box, layer by layer, with directions and shapes, so the bot can check its own work or study an existing building |
| `break_blocks` | Clears blocks (never bedrock; can be disabled in config) |
| `say` | Talks in server chat |

All world access is marshalled onto the main server thread; the LLM loop itself runs on a
worker thread so the server never blocks on the API. Block changes are applied a configurable
number of blocks per tick (`bot.blocks-per-tick`), so a large build never stalls the tick loop
and visibly grows out of the ground instead of appearing at once.

Safety rails (see `config.yml`): max blocks per task, max build radius, max agent iterations,
a toggle for block breaking, and an undo journal of the last task.

## Building

Requires **JDK 25** and Maven (Minecraft 26.1+ servers and the 26.x Spigot API are Java 25):

```sh
cd claudecraft
mvn package
```

The shaded plugin jar is produced at `target/ClaudeCraft-2.0.0.jar`. The Anthropic Java SDK
(and its OkHttp/Jackson dependencies) are relocated under `dev.claudecraft.libs.*` so they
cannot conflict with other plugins.

## Installing

1. Drop `ClaudeCraft-2.0.0.jar` into your server's `plugins/` folder (Spigot/Paper 26.4.1, Java 25).
2. Provide an API key either by:
   - setting `api-key` in `plugins/ClaudeCraft/config.yml`, or
   - exporting `ANTHROPIC_API_KEY` in the environment of the server process.
3. Restart the server (or `/claudecraft reload` after editing the config later).

## Commands & permissions

| Command | Permission (default) | Description |
|---|---|---|
| `/ask <msg>` (or `@claude <msg>` in chat) | `claudecraft.ask` (everyone) | Chat with Claude |
| `/ask clear` | `claudecraft.ask` | Forget your conversation |
| `/bot spawn` / `despawn` | `claudecraft.bot` (op) | Deploy / remove the bot |
| `/bot task <description>` | `claudecraft.bot` (op) | Give the bot a job |
| `/bot stop` | `claudecraft.bot` (op) | Cancel the current job |
| `/bot undo` | `claudecraft.bot` (op) | Revert every block the last job changed |
| `/bot status`, `/bot say <msg>` | `claudecraft.bot` (op) | Inspect / talk |
| `/duel <easy\|normal\|hard>` | `claudecraft.duel` (everyone) | Fight the bot; nobody dies or loses items to it |
| `/duel stop` | `claudecraft.duel` | Give up the current duel |
| `/claudecraft reload` | `claudecraft.admin` (op) | Re-read config.yml and rebuild the API client |
| `/claudecraft stats` | `claudecraft.admin` (op) | Token usage and prompt-cache hit rate since startup |
| — | `claudecraft.bypass-cooldown` (op) | Exempt from the chat cooldown |

## Configuration highlights (`config.yml`)

- `model` — defaults to `claude-opus-5-6`; `chat.model` / `bot.model` override it per feature.
- `chat.effort` / `bot.effort` — reasoning effort (`low` … `max`). Chat defaults to `low` for
  snappy replies, the bot to `high`.
- `api.max-retries`, `api.timeout-seconds`, `api.cache-ttl` (`5m` or `1h` prompt cache).
- `chat.trigger`, `chat.broadcast`, `chat.history-limit`, `chat.history-ttl-minutes`,
  `chat.cooldown-seconds`, `chat.system-prompt`.
- `bot.entity-type` — any living entity (default `VILLAGER`). A true player-skin NPC requires
  NMS packets or Citizens/ProtocolLib, which the pure Spigot API doesn't expose; the bot is a
  named, invulnerable, AI-disabled entity instead.
- `bot.max-blocks-per-task`, `bot.max-build-radius`, `bot.max-iterations`, `bot.allow-breaking`,
  `bot.blocks-per-tick`, `bot.observe-radius`, `bot.undo`, `bot.system-prompt`.

## Development & testing

- Design details: [docs/architecture.md](docs/architecture.md). Contributor/agent notes
  (build constraints, threading rules, shading pitfalls): [CLAUDE.md](CLAUDE.md).
- End-to-end tests live in [test-client/](test-client/) (mineflayer headless client):
  `test.js` exercises the command/chat wiring; `duel-test.js` fights duels; `live-test.js` runs a full build task,
  independently verifies the placed blocks, then checks `/bot undo`. Both expect a local
  Paper 26.4.1 server in `test-server/` (gitignored — it holds your API key and world data).
- The client's protocol version is `MC_VERSION` (default `26.4.1`). If your installed
  `minecraft-data` does not yet know 26.4.1, run the server with ViaVersion and set
  `MC_VERSION=26.1`, or upgrade `mineflayer`/`minecraft-data`.

## Notes

- Chat requests use adaptive thinking and short token limits; bot tasks use adaptive thinking,
  configurable effort, prompt caching (a fixed breakpoint after the system prompt + tools and
  a moving one on the newest tool results), and echo thinking blocks back across tool turns,
  as required by the API.
- The plugin talks directly to `api.anthropic.com` via the official Anthropic Java SDK.
- Each `/bot task` resets the block budget and starts a fresh undo journal.
