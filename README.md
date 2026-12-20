# Claude Companion (Fabric, Minecraft 26.4)

A client-side mod that puts Claude in your game:

- **Private chat:** type `@claude <message>` (or `@c <message>`, or `/claude <message>`). The message never goes to the server, and only you see the answer.
- **It sees your game:** each question includes your position, health, food, inventory, what you're looking at, nearby mobs, the time and weather, the last few chat lines. It only takes a screenshot of your screen when you ask it to look ("take a screenshot", "what's this?", "look at this").
- **Voice:** Claude answers out loud in a natural-sounding voice (Piper). **Hold B** while you talk and let go to send; Whisper turns your speech into text. Both run on your PC, so your voice never leaves your computer.
- **Companion:** a small floating Allay named "Claude" follows you around. Only you can see it. Press **J** to show or hide it.

It uses **Claude Code on your PC with your Claude subscription**, so no API key is needed.

**Download the mod:** [claude-companion-0.16.0.jar](https://github.com/Genys1/claude-companion/raw/main/download/claude-companion-0.16.0.jar) (on the GitHub page, click the jar in the `download` folder, then the download button).

## Install (Windows)

1. **Fabric:** download the installer from https://fabricmc.net/use/installer/ and install it for Minecraft **26.4**.
2. **Fabric API:** download the 26.4 version from https://modrinth.com/mod/fabric-api and put it in `%appdata%\.minecraft\mods`.
3. **This mod:** download `claude-companion-0.16.0.jar` (link above) and put it in the same `mods` folder.
4. **Claude Code:** open PowerShell and run:
   ```
   irm https://claude.ai/install.ps1 | iex
   ```
   Then run `claude` once and sign in with your Claude account. Claude Code needs a Pro or Max plan to use a subscription. Close it when you're signed in.
5. Start Minecraft with the **Fabric** profile.

## First test: do it in singleplayer

Open a singleplayer world and type `@claude hi, what am I looking at?`. You should see `[You → Claude] ...`, then a few seconds later `[Claude] ...`, and hear the answer read aloud.

Only use it on a server after this works. If something were broken, an `@claude` message could go to public chat.

## Settings menu

Press **Esc** and click the orange **sparkle button** next to "Options..." (or type `/claude settings`). It has:

- **Voice replies** on/off, **Voice volume**, **Voice speed**, **Voice** (choose from the voices installed in Windows) and **Test voice**
- **Screenshots** on/off: on means Claude takes one only when you ask it to look; off means never
- **Send chat** on/off: whether Claude sees recent chat
- **Companion** on/off
- **Edit personality:** opens `CLAUDE.md` in Notepad
- **Stop talking:** stops the voice and cancels a question

## Money and PvP

- **Ask inside menus:** open the auction house, orders, a shop or a chest, then **hold B** and ask ("is this a good price?", "what should I sell first?"). Claude reads every item in the menu, with its lore and prices.
- **Open the AH or orders by asking:** "open the auction house for elytra" or "check orders for netherite". Claude runs `/ah <item>` or `/orders <item>`, but only when you ask. If DonutSMP uses different commands, change `ahCommand` / `ordersCommand` in the settings file (`{item}` is the item). You can turn this off in settings.
- **Notebook:** Claude saves prices it sees, your trades, and anything you tell it to remember (like base coordinates) in `memory.md`, and reads it with every question, even after a restart. Ask "what did elytra sell for?" later. Open it with **Edit notebook** in settings or `/claude memory`.
- **Death tips:** when you die, Claude gives one short tip based on the death message, your gear and the visible gear of players near you. Turn it off in settings.
- **Kit check:** `/claude kit` rates your armor, enchantments, weapon, totems, pearls and food and names the most important upgrade.

- **Web access (off by default):** turn on **Web access** in settings and Claude can search the web and read pages, like price sites and the DonutSMP wiki. Answers that need a lookup take 10–30 seconds. It can only read: it never logs in or buys anything.

Claude only ever advises, except opening the AH or orders when you ask. It never plays, clicks, buys or warns you about players automatically.

## Waypoints

One waypoint can cover more than one block. Ask "mark my farm from 90 63 190 to 110 63 210" for an area (each side up to 64 blocks), or "mark the spawners at 50 20 50, 52 20 50 and 54 20 50" for several separate blocks (up to 33).

- **Ask Claude:** "mark this spawner as skeleton spawner, make it red", "save here as base", "rename base to home", "delete the old farm waypoint", "how far is home and which way?".
- **Or use commands:** `/claude waypoint add <name>` marks the block you're looking at (or the one you're standing on), plus `/claude waypoint delete|hide|show <name>` and `/claude waypoints` to list them.
- Each waypoint **highlights its block** with a coloured outline and a label with its name and distance, visible through walls. When it's too far to draw, the label floats in its direction.
- Waypoints are saved per server and per singleplayer world, in `claude-companion/waypoints/`. Turn the highlights off with **Waypoints** in settings.

## What Claude notices (events)

The mod watches for things that happen and keeps the last 60 as short lines: blocks you mine, items you pick up or use, damage (and from what), eating and hunger, opening and closing containers (and what you took or put in), deaths, respawns, dimension changes, players coming into view, hostile mobs close by, weather and day/night changes, server messages and big changes in the tab list. Repeats are merged ("Mined 40x Stone").

These events are added to your next question, so Claude knows what you've been doing. Nothing is sent to Claude by itself: it all stays on your PC until you ask something.

Players only count when you can actually see them (line of sight, not invisible), so Claude never gets information through walls.

Type `/claude debug` to see everything the mod currently detects: game state, events, scoreboard, tab list, chat, waypoints, schematics, mods and server commands.

## Price checks

Ask "how much are diamonds, netherite and elytras?" (up to 3 items at once) and Claude:

1. Stops you (lets go of your movement keys) so the menu can open, even if you were walking
2. For each item, opens the auction house, reads 3 pages (it only ever clicks the next-page arrow; change `ahPages` in `config/claude-companion.properties` for more or fewer, up to 10), closes it, then does the same for **buy orders**
3. Waits a moment between menus, so the server isn't sent commands back to back
4. Gives you one short summary: for each item the cheapest price for **1 and for 64** on the AH, and the best price buy orders pay, so you know where to buy cheapest and what you could sell for right away
5. If **Web access** is on, it also compares with the price trackers donut.build and donut.coflnet.com
6. Saves the prices in its notebook

Price checks only read. They never buy or sell anything, and if a buy screen ever opens they stop and close it. Close a menu yourself or type `/claude stop` to cancel. Asking Claude to just open the AH or orders also stops you first.

## What Claude can see

Each time you ask, Claude gets:

- Your gear and inventory, with the enchantments on every enchanted item
- Your ender chest, as it was the last time you opened it
- Your potion effects and the scoreboard sidebar (money, shards, kills)
- The last 20 chat lines
- Your installed mods
- The commands this server lets you use
- The menu you have open
- A screenshot, only when you ask it to look

Claude can also **suggest a command**, like "take me home" → `/home base`. It shows the command in chat, and it **only runs if you press Y or click [Run]**. It never runs one by itself. The suggestion expires after 30 seconds. You can turn this off in settings ("Commands").

## Buy orders

Ask Claude to order something, like "order me 64 diamonds" or "make orders for 2 stacks of iron and a stack of oak logs" (at most 2 items at a time).

1. Claude stops you, opens `/orders` and reads what people are paying now.
2. It picks a price just above the best order (or uses yours if you said one) and shows it in chat with the total: **press Y or click [Order]** to go ahead, or [Cancel]. Nothing is ordered before that.
3. The mod stops you, opens `/orders`, clicks the chest, clicks an empty slot, picks the item, types the amount and the price, and presses confirm. **It only confirms if the screen shows the same amount and price you agreed to.**

If it meets a screen it doesn't understand it stops and leaves the menu open, so you can finish it yourself or press Esc. Every screen it saw is written to `claude-companion\order-log.txt`: send that file if it gets stuck, so it can be fixed for DonutSMP's exact menus.

Whenever the mod opens the AH or orders for you, it first shows a short "Stopping you..." screen, so you stop even if you're holding W.

## Schematics

Shows a build from a schematic file as a see-through preview in the world, like Litematica, so you can build it block by block. It only shows things: it never places blocks for you.

1. Put `.litematic`, `.schem` (WorldEdit) or `.nbt` (structure block) files in `claude-companion\schematics` (type `/claude schematic folder` to open it). Files in Litematica's `schematics` folder work too.
2. Stand where the build's corner should go and type `/claude schematic load <name>`, or ask Claude: "load my house schematic here".
3. Build it:
   - Blocks still to place show as the **real block, see-through and tinted blue** (stairs look like stairs, glass like glass), so you can tell what goes where at a glance
   - **Red** boxes are the wrong block, **orange** ones face the wrong way
   - Look at a block and the bar above your hotbar says what goes there ("Place: Oak Stairs (facing north)")
   - Ask Claude "what do I still need?" for the materials left (in stacks, compared with your inventory) and which layer to do next

| Command | What it does |
|---|---|
| `/claude schematics` | List files and show the loaded one |
| `/claude schematic load <name>` | Load a schematic at your feet |
| `/claude schematic here` | Move it to where you stand |
| `/claude schematic rotate` | Turn it 90 degrees |
| `/claude schematic up` / `down` / `all` | Show one layer at a time, or all |
| `/claude materials` | Open the farm materials screen: every block, how many are left, how many you have and what's missing (also in the Claude settings menu) |
| `/claude schematic unload` | Remove it |

The loaded schematic is saved per server, so it's still there next time you join.

## Voice

- The first time Claude speaks, the mod downloads the voice program and the voice you picked (about 80 MB). The first time you hold **B**, it downloads Whisper and its speech model (about 150 MB, or 490 MB for "Accurate"). Progress shows above your hotbar. After that it's instant and works offline.
- Until a download finishes, Claude uses the Windows voice.
- Pick a voice in the settings menu: six natural voices (US and UK), or any Windows voice. Use **Test voice** to hear it.
- **Hearing: Whisper / Windows** switches between Whisper (hold B) and the older Windows recognizer (press B, say one sentence). **Whisper: Fast / Accurate** picks the speech model.
- If the microphone doesn't work: Windows Settings → Privacy & security → Microphone → turn on "Let desktop apps access your microphone".
- If Whisper says a DLL is missing, install the "Microsoft Visual C++ Redistributable (x64)" from Microsoft.

## Commands

| Command | What it does |
|---|---|
| `@claude <message>` / `@c <message>` / `/claude <message>` | Ask Claude |
| `/claude debug` | Show everything the mod currently detects |
| `/claude` | Talk mode on/off: everything you type in chat goes to Claude, not the server |
| **B** key (hold) | Talk to Claude: hold while you speak, let go to send |
| **J** key | Show or hide the companion |
| `/claude voice on\|off` | Read replies aloud |
| `/claude screen on\|off` | Allow screenshots when you ask Claude to look |
| `/claude chat on\|off` | Send the last few chat lines with each question |
| `/claude companion on\|off` | Show or hide the companion |
| `/claude waypoint add <name>` | Waypoint on the block you look at |
| `/claude waypoint delete/hide/show <name>` | Change a waypoint |
| `/claude waypoints` | List waypoints with distance and direction |
| **Y** key / `/claude yes` | Run the command Claude suggested |
| `/claude no` | Cancel the suggested command |
| `/claude kit` | Rate your PvP kit |
| `/claude memory` | Open Claude's notebook |
| `/claude settings` | Open the settings menu |
| `/claude stop` | Stop talking or cancel the current question |

You can change both keys in Options → Controls → Key Binds → Claude Companion.

## Settings and personality

- Settings: `%appdata%\.minecraft\config\claude-companion.properties`
  - `claudeCommand`: the mod looks for Claude Code by itself. If it still isn't found, put its full path here with forward slashes, for example `C:/Users/YOU/.local/bin/claude.exe`
  - `voiceName`, `voiceVolume` (0 to 100), `voiceRate` (-10 to 10): easier to change in the settings menu
  - `speechLanguage`: for push-to-talk, for example `en-US`
  - `model`: optional Claude model name
- Personality: `%appdata%\.minecraft\claude-companion\CLAUDE.md`. Edit it to change how Claude talks.

## Token use

Each question is a short, fresh call to Claude Code: a small system prompt (your personality file), only the tools the companion needs (Read, plus web search if it's on), no MCP servers, and the last 6 exchanges instead of the whole conversation. Big parts (server command list, tab list, mods, ender chest, schematics) are only sent when your question is about them. A normal question is about 5,000 tokens. Long-term memory is the notebook, waypoints and schematics, which are saved in files.

If your Claude Code is too old for these options, the mod falls back to a plain call that uses more tokens: update Claude Code to fix that (`claude update`).

## Good to know

- Each question takes a few seconds, because it starts Claude Code in the background. One conversation lasts until you close Minecraft.
- Claude can only look and talk. Claude Code is started with only the Read tool, so it can't run commands, change files or control your character.
- Your game info, the screenshot and recent chat (including other players' messages) are sent to Anthropic, the same as anything else you send Claude. Use `/claude screen off` and `/claude chat off` if you don't want that.
- Nothing is sent to the server: the companion is never clicked or attacked, and `@claude` messages are stopped before they are sent. Still, every server has its own rules about client mods, so check DonutSMP's rules.

## Building from source

You need Java 25. Run `gradlew build`; the jar ends up in `build/libs/`.
