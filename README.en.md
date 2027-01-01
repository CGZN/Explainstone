# Explainstone Mod

[简体中文](README.md) | English

Note: this mod was developed with the help of AI. This README has been reviewed by a human.

Drop Ogg music onto your server and let everyone listen together through a placeable **speaker block**.

> Current release: 6.7.5. Since 6.4 the fetching experience for missing tracks was reworked; 6.5 upgraded and hardened the audio decoding stack (Concentus 1.2 / JOrbis 0.0.17); 6.6 improved the GUI; 6.7 focuses on bug fixes and technical debt cleanup (6.7.5 fixes 61 issues from the module audit and porting review, including automatic chunked transfer for very large playlists).
> Some known limitations remain — see "Known Limitations" at the end. Back up your world before upgrading or installing.

---

## What is this
The main feature of this mod is a singing stone (the speaker block). It targets MCJE 1.12.2 and requires Forge.

The original mod was created by **GINKA_3L96WW1**.
This mod is a from-scratch reimplementation that follows the gameplay of the **newer versions of the original mod**. In its core gameplay it is essentially identical to the original.

## What it does

- **Explainstone + Songmelyn**: five stone materials — stone / cobblestone / granite / diorite / andesite.
- **A decorative piece**: a Broadcast Transmitter (a block with four facings). Looks only — no GUI, no redstone, no crafting recipe; it is available from the creative inventory.
- **Play music**: these blocks play audio files supplied by the user. Besides play and stop, playback can be paused with progress retained.
- **Manage playlists**: tick tracks in the GUI, then "Submit and play" does it in one step.
- **Two playback modes**: sequential (stops at the end) and single-track repeat.
- **Automatic registration of new songs**: drop `.ogg` files into `music/` — no game restart needed, they usually show up in the list within a second or two. Files with the wrong format or an oversized file are moved into `rejected/`, and the upload page lists them at the bottom with the reason.
- **Support for a modern codec**: Opus-encoded audio can be played back; it takes little space and sounds good.
- **Solid multiplayer support**: a client can upload songs from its local `music/` to the server, and also automatically downloads songs queued by other players. The playlist, the current track and the playback position are all decided by the server; everyone standing nearby hears the same position. There are a few compatibility restrictions — please read the documentation carefully.
- **Optional library cap**: the server owner can set a limit for the whole library in `settings.json` (`0` = unlimited); `/es server usage` shows how much is used and how much is left.
- **Automatic fetching of missing tracks**: tracks in the playlist that this device lacks are downloaded automatically in priority order, and tracks already played are not downloaded again; `/es fetch <number or track name>` fetches one manually without interrupting an ongoing download.
- **Clearer GUI and upload statuses**: when the window is short, the left column of the main GUI pages automatically; the upload page shows a status per row (uploaded / uploading / retrying / waiting / blocked / rename needed / ready / rejected), and flags same-content-different-name or same-name-different-content conflicts as "rename needed" with an explanation.

## Requirements

| Item | Requirement |
| --- | --- |
| Game version | Minecraft **1.12.2** |
| Mod loader | Minecraft Forge **14.23.5.2864** (recommended; versions such as 2859 will probably work too) |
| Java | **Java 8** |
| Installation | **Required on both client and server** (with one side missing, the handshake rejects you). **Only interoperates with 6.2.2 and later** — 6.2.1 and older cannot connect, see "Known Limitations" below |
| Memory | 2 GB or more recommended for the server; the client can use whatever it normally does |

## Download

Compiled jars are on the [Releases](https://github.com/CGZN/Explainstone/releases) page. Only some versions are provided.

To build it yourself, see "Building from source" at the end.

## Installation

1. Prepare the environment.
2. Put the jar file into `mods/`. For singleplayer it only needs to be on the client. For a server, put the jar into the server's `mods/`.
3. Start the game (or the server). `config/explainstone/` is generated automatically on first launch.

## Quick start

1. **Prepare your music**: put `.ogg` files into `config/explainstone/music/` (Vorbis or Opus both work; use mono if you want positional audio)
   - Singleplayer: `.minecraft/config/explainstone/music/`
   - Server: you can put them in the singleplayer directory and upload them later, or place them directly into `config/explainstone/music/` in the server's root directory.
2. Enter the game, take an Explainstone or a Songmelyn from the **Explainstone** tab of the creative inventory, and place it on the ground.
3. **Right-click the block** to open the GUI: the right side lists the tracks the server already has; tick the ones you want and click "Submit and play"
   (it **replaces** the block's current list with your selection and starts playing from the beginning of the first track). You can also do it in two steps: "Submit" and then "Play".
   If your selection is exactly the current list, "Submit and play" will not rewrite the list and simply plays it.
4. You can operate it by right-clicking within 8 blocks; the GUI also lets you adjust **volume** (0–100) and **audible range** (8–48 blocks).
   The "Play mode" button in the left column switches between "sequential" and "single-track repeat".

Tip: songs newly dropped into `music/` are registered automatically within a second or two (the server log shows `catalog add …`).

## Commands

All commands have the short alias `/es`. Most subcommands need a target block selected first:

| Command | Purpose |
| --- | --- |
| `/es target` | Select the nearest speaker (within 8 blocks); `/es target <x> <y> <z>` selects specific coordinates |
| `/es list` | List the tracks in the server catalog (with their numbers) |
| `/es add <numbers…>` / `/es del <numbers…>` | Add / remove tracks in the block's list |
| `/es add all` / `/es none` | Select all / clear all |
| `/es show` | Show the block's current list |
| `/es play` / `/es pause` / `/es stop` | Play / pause (keeping progress) / stop |
| `/es vol <0-100>` / `/es range <8-48>` | Volume / audible range |
| `/es mode seq\|repeat` | Sequential / single-track repeat (note 1: this is exactly what the top-right button toggles; note 2: shuffle is not supported — only these two modes) |
| `/es status` | Current state, position, duration, volume, range, mode, and whether this device can output sound (and why not) |
| `/es query` | Request a one-off state snapshot of that block from the server (for troubleshooting) |
| `/es near` | List nearby explainstones (coordinates, current track, volume, whether this device can output sound) |
| `/es upload <filename>` | Upload **one** song from the local `music/` to the server (`.ogg` may be omitted; one song at a time) |
| `/es fetch <number or track name>` | Manually fetch one track this device does not have yet (does not interrupt the current download; reports if it is already cached) |
| `/es reload` | Rescan the server's `music/` directory and also check `store/` for broken files |
| `/es adoptcache` | Move tracks that exist in the local `cache/` but not in the library into `store/` (singleplayer only, including the host of a "Open to LAN" world — see "Data and configuration" below) |

Subcommands that need admin (OP level 2 or above) or the console:

| Command | Purpose |
| --- | --- |
| `/es server rescan` | Rescan `music/` and verify `store/` right away (the only rescan entry on a dedicated server) |
| `/es server adopt` | When the index cannot be read, claim the audio already in `store/` back into the catalog (does nothing in a normal state) |
| `/es server del <name or sha1>` | Unlist a track: deletes both the blob and the index entry, so nobody can play it |
| `/es server usage` | Show how much the drop folder and the library use, and the caps (any player may ask) |
| `/es server purge` | Clear the originals in `music/` and everything in `rejected/` (never touches `store/`, so no track is unlisted) |
| `/es server whoami` | Show your admin level on this server (any player may ask) |

## Data and configuration

Everything lives under `config/explainstone/`:

| Path | Location | Description |
| --- | --- | --- |
| `music/` | Server (main world in singleplayer) | **Drop folder**: `.ogg` files placed here are registered automatically (discovery only; deleting the original does not affect already-registered tracks) |
| `rejected/` | Server (main world in singleplayer) | **Rejected area**: wrong format, empty files, files over the per-file limit, or leftovers from removal are moved here; the upload page lists them at the bottom |
| `store/` | Server | Audio blobs stored by content hash (where downloads and uploads land); in singleplayer this is the local library |
| `index.ndjson` | Server | Track index (name, size, duration, source, codec), one track per line |
| `deleted.ndjson` | Server | Removal log: which contents were deleted, used to tell players "the admin unlisted this" |
| `history.ndjson` | Server | Content history: which names a piece of content has had, and who uploaded it |
| `local-index.ndjson` | Client | Local audio index: records the content hash of each file in `music/`, plus per-server upload relations (unsent / pending / rename needed / deleted) and last results; automatic upload and the "uploaded / rename needed" state on the upload page are based on it |
| `settings.json` | Server | Limits and settings: per-player bytes / tracks, drop-folder total, library total, hashing threads, interval for rescanning `music/` (`scanIntervalSeconds`, 0 = automatic) |
| `cache/` | Client | The multiplayer library: cache of audio downloaded from servers (`<sha1>.ogg`); `/es adoptcache` moves the ones the local library lacks into `store/` |

The legacy `limit.json` is renamed to `settings.json` on first read (contents preserved; missing fields take defaults).

**Deleting songs takes two different actions**:

- Removing the file from `music/` only takes away the copy in the drop folder — an already-registered track keeps playing, because playback reads the content-addressed copy in `store/`.
- To **unlist** a track from the catalog, use `/es server del <name or sha1>` (admin / console only): it deletes both blobs and the index entry, so nobody can play it any more.

Unreferenced leftovers in `store/` are moved into `rejected/` at startup / login / logout rather than deleted immediately. Do not edit these ledgers by hand (`index.ndjson` / `deleted.ndjson` / `history.ndjson`) — the server maintains them.

**Cache can become library**: songs you played on someone else's server land in the local `cache/`, and are lost when you switch servers or clear it. In singleplayer (including the host of an "Open to LAN" world), run `/es adoptcache` once: anything the library does not have yet is registered as a track and its blob moved into `store/`, after which it shows up in the list as usual. Content already in the library is skipped and non-conforming files stay where they are in `cache/`. Names prefer the last one used before; content never named gets the hash name (`<sha1>.ogg`).

Self-check: in singleplayer, pressing "Global sync" in the GUI (or running `/es reload`) rescans `music/` and also verifies `store/` —
if the entity for an indexed track is gone, it is restored from the original in the drop folder; if neither exists, the entry is dropped.
The result is reported in chat ("Rescanned: N audio files, nothing broken in store/"; when repairs happened, it breaks the count down into restored / dropped / deferred).
On a multiplayer server a client does not do this on other players' behalf: a dedicated server neither rescans nor audits, and the admin can run `/es server rescan` server-side.

## Known limitations

- Although it has been tested in practice and code-reviewed, the mod may still contain undiscovered bugs.
- When the server (including the integrated server in singleplayer) drops ticks, progress reconciliation triggers frequently, which sounds like repeated slight position jumps.
- **Only the Ogg container (`.ogg`) is accepted, with Vorbis and Opus codecs**. Files such as mp3 / flac / wav are not converted automatically.
- **File names cannot be Windows reserved device names** (such as `CON.ogg`, `PRN.ogg`, `AUX.ogg`, `NUL.ogg`, `COM1.ogg`–`COM9.ogg`, `LPT1.ogg`–`LPT9.ogg`): such files are not registered and cannot be uploaded; rename them to use them.
- **Use mono files if you want positional audio**: OpenAL only spatializes mono sources, so stereo sources sound like background music stuck to your face.
  Convert with `ffmpeg -i in.ogg -ac 1 out.ogg` (mono sources have had real positional audio since 3.0, verified in practice).
- **Multiplayer requires 6.2.2**: the server's `acceptableRemoteVersions` is `[6.2.2,7.0.0)`, so **any client older than 6.2.2 is rejected at login when joining a 6.2.2 server**; upgrade both ends to 6.2.2 or later.
  The symptom is a `Server Mod rejections` line in chat when joining, with the versions of both sides — this is not a network problem; upgrade both ends to the same version.
  6.2.2 does not connect to older versions (the Trumpet item was removed, changing the registry and local resources); **6.x and 5.x or anything older do not connect in either direction**.
- **The Trumpet item was removed in 6.2.2**: any Trumpet left in old worlds or inventories becomes a missing item; move them out before upgrading. The Broadcast Transmitter remains.
- **In singleplayer, tracks may show as "not playable" for the first few seconds** after loading a world: the list has to arrive from the server first so a name can be mapped to a piece of content. It recovers by itself, no manual refresh needed. The same applies on multiplayer servers, though it is usually not noticeable.
- **Single file limit 32 MiB**; a block's list holds at most **256 tracks**.

## Building from source

You need **JDK 8**, plus network access on the first build (to fetch Forge / MCP):

```bash
./gradlew build          # macOS / Linux
gradlew.bat build        # Windows
# Output: build/libs/explainstone-<version>.jar
```

The unit tests are pure logic (the `logic/`, `media/` and `audio/` interfaces do not reference Minecraft types), so `./gradlew test` does not need the game classpath;
JUnit is bundled in `libs/`, so it runs offline too. If your default JDK is not 8, see the notes in `gradle.properties`.

## Source layout

```
src/main/java/com/ginka/explainstone/
├── block/        Blocks (right-click entry, facing, playback switch, shape)
├── tile/         Block entity: list, timeline, volume/range/mode
├── server/       Server side: catalog scanning, content-addressed audio storage, upload sessions and quotas
├── media/        Ogg container parsing and codec detection (duration, channels, chunked I/O)
├── audio/        Playback interfaces (no Minecraft, no LWJGL, unit-testable)
│   └── openal/   OpenAL implementation: decode (Vorbis / Opus) → persistent source
├── playback/     Playback timeline and seek decisions
├── net/          Network packets (state snapshots, roster batching, list submission, file chunks, upload replies)
├── client/       Client: catalog cache, downloads, uploads, auto-upload, commands
│   └── gui/      Main GUI and upload GUI
├── speaker/      Playback mode enum
├── download/     Download tasks
├── util/         Logging (the single logging exit, split by level into latest.log / debug.log)
└── logic/        Pure logic (no Minecraft dependency, covered by unit tests)
```

## License and credits
- This software is licensed under MPL-2.0. Original artwork (if any) is licensed under [CC BY](https://creativecommons.org/licenses/by/4.0/).
- This mod is not a commercial project and is not intended for profit. Using it for profit is strongly discouraged. Unlawful use by others may face legal consequences.
- Functionally, this mod can be considered similar to these two mods — [Explainstone and Songmelyn](https://github.com/3L96WW1/explainstone-and-songmelyn) and [Explanation-Stone](https://github.com/Mcking-Gong/Explanation-Stone) — while the technical details differ. Neither of those mods endorses this one.
- The "Songmelyn" artwork in this mod is modified from artwork in [Explainstone and Songmelyn](https://github.com/3L96WW1/explainstone-and-songmelyn). That mod's author is [3L96WW1](https://github.com/3L96WW1), and other contributors include [these people](https://github.com/3L96WW1/explainstone-and-songmelyn/graphs/contributors).
- The "Explainstone" artwork in this mod is modified from [Explanation-Stone](https://github.com/Mcking-Gong/Explanation-Stone), whose author is [Mcking-Gong](https://github.com/Mcking-Gong).
- Copyright of the Explainstone texture assets belongs to Mojang.
- The build is based on Minecraft Forge and MCP, under their respective licenses.
- Opus decoding uses **Concentus 1.2** (unmodified upstream release jar, based on libopus 1.3.1, BSD-3-Clause), whose classes are bundled into the main jar; see [`libs/CONCENTUS-PATCHES.md`](libs/CONCENTUS-PATCHES.md). The full license text is in `LICENSE-concentus.txt` at the jar root.
- Vorbis decoding uses **JOrbis 0.0.17** (LGPL-2.1). To avoid hitting the older jar bundled with Minecraft (which uses the same package names), this mod bundles a copy whose packages were only relocated (logic unchanged); see [`libs/JORBIS-RELOCATED.md`](libs/JORBIS-RELOCATED.md). The full license text is in `LICENSE-jorbis.txt` at the jar root.
- If you have any objection to this repository, please contact the author.

## Feedback

Please report problems and suggestions in this repository's Issues. When reporting a problem, please include:
the game version, the Forge version, whether it was singleplayer, the mod version on both client and server, and the `Explainstone`-related lines from `logs/latest.log`.
