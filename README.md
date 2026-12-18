# Claude Companion (Fabric, Minecraft 26.4)

A client-side mod that puts Claude in your game:

- **Private chat:** type `@claude <message>` (or `@c <message>`, or `/claude <message>`). The message never goes to the server, and only you see the answer.
- **It sees your game:** each question includes your position, health, food, inventory, what you're looking at, nearby mobs, the time and weather, the last few chat lines, and a screenshot of your screen.
- **Voice:** Claude's replies are read aloud by the Windows voice. Press **B** and say one sentence to talk to Claude (push-to-talk).
- **Companion:** a small floating Allay named "Claude" follows you around. Only you can see it. Press **J** to show or hide it.

It uses **Claude Code on your PC with your Claude subscription**, so no API key is needed.

**Download the mod:** [claude-companion-0.2.0.jar](https://github.com/Genys1/claude-companion/raw/main/download/claude-companion-0.2.0.jar) (on the GitHub page, click the jar in the `download` folder, then the download button).

## Install (Windows)

1. **Fabric:** download the installer from https://fabricmc.net/use/installer/ and install it for Minecraft **26.4**.
2. **Fabric API:** download the 26.4 version from https://modrinth.com/mod/fabric-api and put it in `%appdata%\.minecraft\mods`.
3. **This mod:** download `claude-companion-0.2.0.jar` (link above) and put it in the same `mods` folder.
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
- **Send screenshot** and **Send chat** on/off: what Claude gets to see
- **Companion** on/off
- **Edit personality:** opens `CLAUDE.md` in Notepad
- **Stop talking:** stops the voice and cancels a question

## Commands

| Command | What it does |
|---|---|
| `@claude <message>` / `@c <message>` / `/claude <message>` | Ask Claude |
| **B** key | Push-to-talk: say one sentence |
| **J** key | Show or hide the companion |
| `/claude voice on\|off` | Read replies aloud |
| `/claude screen on\|off` | Send a screenshot with each question |
| `/claude chat on\|off` | Send the last few chat lines with each question |
| `/claude companion on\|off` | Show or hide the companion |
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

## Good to know

- Each question takes a few seconds, because it starts Claude Code in the background. One conversation lasts until you close Minecraft.
- Claude can only look and talk. Claude Code is started with only the Read tool, so it can't run commands, change files or control your character.
- Your game info, the screenshot and recent chat (including other players' messages) are sent to Anthropic, the same as anything else you send Claude. Use `/claude screen off` and `/claude chat off` if you don't want that.
- Push-to-talk uses Windows' built-in speech recognition. If it fails, install an English speech language in Settings → Time & language → Speech.
- Nothing is sent to the server: the companion is never clicked or attacked, and `@claude` messages are stopped before they are sent. Still, every server has its own rules about client mods, so check DonutSMP's rules.

## Building from source

You need Java 25. Run `gradlew build`; the jar ends up in `build/libs/`.
