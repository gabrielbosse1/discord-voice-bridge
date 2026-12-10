# AGENTS.md - Discord Voice Bridge

Notes for working in this repo. Minecraft 26.4, Fabric, Java 25. Mod id: `discord_voice_bridge`.

## Rules

1. Server-side only. All runtime code lives in `com.discordvoicebridge`, `fabric.mod.json` is `environment: "server"`, the entrypoint is a `DedicatedServerModInitializer`.
2. English in code, config and comments. User-facing strings go through `Lang.get(key, args...)`; `pt_br.json` is the default, `en_us.json` the fallback. Every key must exist in both files.
3. No Discord slash commands or listeners. The JDA bot is headless audio, `GUILD_VOICE_STATES` intent only. `/dvc` is the player-facing menu (list the Discord voice users + per-user mute/volume, personal to each player); `/dvc config` is the admin panel, gated by `discord_voice_bridge.admin` (fabric-permissions-api).
4. Public `de.maxhenkel.voicechat.api` only. The one exception is `SvcBridge.setRawName`, which pokes at the group builder because the public API truncates names to 16 chars. Do not add more reflection on SVC.
5. No new dependencies without a good reason. JDA (plus the jdave/libdave bindings) is shadowed into `discordvoicebridge.jda` / `discordvoicebridge.shaded.*` so its Jackson/OkHttp/Okio/Kotlin/Tink do not collide with other mods. slf4j stays out (Fabric provides it), fabric-permissions-api ships nested via `include`.

## Why 26.x, and why there is no yarn

Mojang moved to year-based versioning (last 1.x was 1.21.11, then 26.1, 26.2, 26.3, 26.4). Starting with the 26.x line the server jars ship with Mojang's official names, and the Fabric ecosystem followed: yarn and intermediary stopped at 1.21.11, loom 1.19 uses the official mappings directly (no `mappings` line), and everything ships with `Fabric-Mapping-Namespace: official`. So this repo compiles against Mojang names (`ServerPlayer`, `ServerLevel`, `PlayerList`, `Component`, ...) and there is no yarn coordinate anywhere.

## Classes

- `DiscordVoiceBridgeMod` - `DedicatedServerModInitializer`. Registers the command callback and `SERVER_STARTED`/`SERVER_STOPPING` lifecycle events. Holds config, bot and SVC plugin singletons; `applyConfig`/`toggleEnabled`/`reloadConfig` wire the admin panel to the live connection.
- `DiscordBotManager` - JDA 6.7.0 with the DAVE session factory from jdave (Discord now enforces E2EE/DAVE encrypted voice; without it the voice server closes every audio session with "E2EE/DAVE protocol required"). `start()` is non-blocking (JDA has no ready callback, only blocking `awaitReady()`), the wait and channel connect run on a daemon thread. `playToDiscord(short[])` is the MC to Discord entry point. Owns the per-session `DiscordMixer` and `LegacyAudioPassthrough`; the JDA combined stream is **not** used for audio anymore (see `DiscordMixer`). Also runs the DAVE-recovery watchdog (JDA restart, capped/cooldown, only for senders that *regressed* — see "Why things are the way they are"). Exposes the Discord-side queries the menu needs: `voiceUsers()` (**excludes our own bot** — it joins the channel but has no audio; filter by self user id, not `isBot()`, or Jockie Music would vanish) / `resolveName()` (display name or username, case-insensitive) / `displayName()`, `isSpeaking(id)`, and the per-(player, sender) mute/volume delegation onto the mixer.
- `DiscordMixer` - the Discord→MC audio path, the true mixer, and the per-sender health monitor. Decodes **every** sender's post-DAVE opus itself (tomp2p, same lib JDA uses) with `frame_size=5760` (120 ms max), splits into 20 ms chunks with exact sample carry-over (music bot frames are ~116 ms — dropping the tail would speed the audio up), and a 20 ms timer emits: one unmodified mono frame to the group sink, plus one frame per player that has a personal setting, where **each sender is weighted individually** (weight 0 = that player muted that sender, else that player's volume for that sender, default 1.0). Mutes/volumes are per (MC player, Discord user) so "mute for me" never touches friends. Every 5 s it logs one `Audio health` line per sender: packet rate, own decode ok/err (+error code), JDA decode count, average volume dB, dominant pitch (autocorrelation, 0.5 s), and state `SPEAKING` / `MUTED-DTX` (packets flowing but < -45 dB) / `SILENT Ns` (no packets) / `+OPUS-ERR`.
- `DaveSessionTapper` - proxy around the JDA `DaveSession` (installed in the DAVE factory). Two jobs: (1) **strip RFC3550 RTP padding** from the post-transport buffer in place before `DaveSession.decrypt` — some senders pad the RTP packet and the trailing bytes break the DAVE `0xFAFA` frame tail; the strip is self-verifying (only fires when removing the last byte's declared padding length lands exactly on the `0xFAFA` marker); (2) logs the first few `decrypt()` calls per user (in size + tail, result, out size + head) so the wire format and E2EE result can be inspected live.
- `SvcBridge` - persistent group, Discord to MC audio via a `StaticAudioChannel` whose targets are the current bridge-group members (synced every tick in `refreshPlayers`; `setBypassGroupIsolation(true)` so isolated-group members still receive it). Players with a personal mute/volume are pulled off the shared channel and get their own `StaticAudioChannel` + `OpusEncoder` (the SVC API has no volume or channel close, so personal channels are kept idle for reuse; count is bounded by unique players who ever had a personal setting). `MicrophonePacketEvent` (via `DvcVoicechatPlugin`, a `VoicechatPlugin` entrypoint) for MC to Discord audio. No bot entity exists.
- `SvcVoicechatPlugin` - interface so the SVC side only loads when SVC is present (loaded reflectively, so the mod never hard-depends on SVC classes).
- `DvcCommand` - the whole `/dvc` tree: `/dvc` (or `/dvc list`) = the menu (title + one row per Discord voice user; nothing else); `/dvc mute|unmute|volume <user> [0-200]` and `/dvc reset <user>` where `<user>` is vanilla `StringArgument.greedyString()` with `DvcUserArgument` autocomplete (quoted-or-unquoted text), resolved by `DiscordBotManager.resolveName` (display name or username, case-insensitive) — names with spaces must be wrapped in `"`; the mute/unmute/volume/reset actions re-send the menu afterwards (MC chat is append-only — there is no in-place message edit). Buttons are `ClickEvent.RunCommand` to the same subcommands (they embed the quoted display name), so clicking and typing are equivalent.
- `DvcUserArgument` - the autocomplete for the `<user>` argument (the argument itself is vanilla `StringArgument.greedyString()`, see above): suggestions are both the username and the display name, each double-quoted when it contains spaces (accepting a suggestion always yields a parseable command, quote typed or not — the suggestion replaces the whole argument); `cmdName` builds the quoted command form used by the menu buttons/hover. The suggestions are wrapped in `SuggestionProviders.serverOnly` because they come from the live Discord bot — 26.4 rejects a plain Brigadier suggestion provider when the tree is synced to a joining client.
- `ConfigCommand` - the `/dvc config` subtree only (`configSubtree()` is attached by `DvcCommand`), so `/dvc` stays player-accessible and only `config` needs `discord_voice_bridge.admin`. On 26.4 the `.requires` gate can only be an always-pass `PermissionProviderCheck` (permission nodes are not evaluable in the tree, see the 26.4 command-tree rules below); the real fabric-permissions-api check runs at execute time in `requireAdmin()`.
- Icon font - vanilla 26.3 ships **no symbol glyphs** (the `unifont` provider is empty; only the three 8px bitmap fonts render), so the menu's status dots are custom PUA code points (U+E000–E003) from `assets/discord_voice_bridge/font/icons.json` (8px bitmap, `tools/make_icons.py` regenerates it). It is merged into vanilla via `assets/minecraft/font/default.json`, which must re-include `minecraft:include/space|default|unifont` or the vanilla characters disappear. Keep the icon height at 8 so it fits a chat line.
- `AudioPipeline` - stereo/mono conversion, JDA frame packing, bounded send queue.
- `Lang` - `{0}`-style key resolution, pt_br first, en_us fallback.
- `DiscordVoiceBridgeConfig` - thread-safe JSON config (read/write lock).

## Why things are the way they are

- Discord to MC audio uses a `StaticAudioChannel` (a plain `GroupSoundPacket` to explicit targets) instead of an `EntityAudioChannel` on a fake player: the SVC client anchors player-sound audio on the tracked entity via `ClientLevel.getPlayerByUUID()` and **returns silence if the entity is not in the local level** — the server only sends entities within the viewer's render distance, so an entity-based channel is only audible near the bot. A static sound has no position, so it plays at full volume anywhere; targets = current bridge-group members (synced in `refreshPlayers`) keep it invisible to everyone else, and `setBypassGroupIsolation(true)` is required because `StaticAudioChannelImpl.broadcast` skips targets sitting in an isolated group. There is no bot entity, so nothing to track, follow, hide or mixin.
- **The Discord→MC opus decode is ours, not JDA's**: JDA's `Decoder.decodeFromOpus` hardcodes `frame_size=960` (20 ms) and a 4096-short buffer, and its combined mixer is fixed at 20 ms per user, so any sender using longer opus frames (high-bitrate music bots send 40-120 ms frames) is dropped with `OPUS_BUFFER_TOO_SMALL` and is silent. `DiscordMixer` decodes every sender with `frame_size=5760` and mixes on its own 20 ms timer. It also makes the health log possible: JDA's per-user decoder never surfaces anything for the frames it rejects.
- **RTP padding must be stripped before DAVE decrypt**: some senders pad the RTP packet (RFC3550) and the padding sits *after* the DAVE frame; libdave's `ParseFrame` then sees a buffer that no longer ends with the `0xFAFA` marker and drops the frame. JDA strips the RTP *header extension* but never the padding. This is the wrapper-side fix from discord.js PR #11449 — the reference DAVE author is explicit that the native lib is not the bug (`Snazzah/davey#15`, `MinnDevelopment/jdave#32`). `DaveSessionTapper` strips it in place (JDA rebuilds the buffer via `ResizingByteBuffer.replace` every frame, so the in-place limit change is safe).
- **DAVE recovery restarts JDA, not the voice connection**: the native DAVE/MLS session is created once per `AudioConnection` and *reused* across `closeAudioConnection`/`openAudioConnection`, so a stuck key-generation survives an in-band reconnect (verified live). A full JDA rebuild is the only re-sync. It is capped (2/session) + 90 s cooldown + only fires for a sender that decoded earlier and then stopped (a regression), because a sender that was *never* decodable is not helped by a restart and would only drop everyone else's audio.
- **Personal mute/volume needs a per-player SVC channel, done at the mix level**: the SVC public API has no per-receiver volume on a channel and no `close()` on channels, so "mute X for me only" cannot be expressed on the shared channel at all. `SvcBridge` therefore routes any player with a non-default setting onto their own `StaticAudioChannel` (one encoder each, since SVC encoders are stateful), and the `DiscordMixer` emits a weighted frame for that player where each Discord sender is scaled by that player's per-sender weight (0 = muted, else the player's volume for that sender). The shared channel keeps getting the unmodified mix, so everyone else is untouched. Channels are kept (target removed) rather than destroyed because the API offers no close; the count is bounded by unique players who ever used a personal setting.
- **The menu icons are a PUA bitmap font, not unicode symbols**: vanilla 26.3's default font renders only ASCII + accented Latin (the `unifont` provider in the client jar is an empty provider list), so `★`/`●`/`✓` would show as the missing-glyph box. The dots live at U+E000–E003 in `assets/discord_voice_bridge/font/icons.json` (8px tall to sit in a chat line), merged in via `assets/minecraft/font/default.json` — which is a full replacement of the vanilla default font, so it must re-include all three of `minecraft:include/space|default|unifont`.
- MC to Discord uses the `MicrophonePacketEvent` (fired per mic packet with the sender, before group routing) because `PlayerAudioListener` only delivers audio a player *receives from others* (as Static/Entity sound, never their own `MicrophonePacket`), so it can never capture a speaker's own voice (a solo member would be dead silent).
- Lifecycle uses `ServerLifecycleEvents` instead of mixin injection into `MinecraftServer`: with loom 1.19 the `DedicatedServerModInitializer` entrypoint compiles normally, so the old `MinecraftServerMixin` was deleted when porting to 26.3.
- 26.x specifics that will bite when editing: `GameProfile` is an immutable record (skin goes in via a third `PropertyMap` constructor arg), `ChatFormatting` lives in `net.minecraft.ChatFormatting`, `ChatEvent`/`HoverEvent` are interfaces with record implementations, `Level` no longer has `spawnEntity` (use `ServerLevel.addFreshEntity`), and the respawn point is `getLevelData().getRespawnData().pos()`.
- **26.4 command-tree rules (why the command code looks like it does)**: every requirement in the tree must be a `PermissionProviderCheck` - a fabric-permissions-api predicate throws `UnsupportedOperationException: ... use PermissionProviderCheck instead` the moment the tree is serialized for a joining player (`CommandBox.canNodeRun` / `convertNodePermissionCheck`); every argument must be a vanilla type registered in `BuiltInRegistries.COMMAND_ARGUMENT_TYPE` (vanilla `StringArgument`/`FloatArgument` wrap the Brigadier types and expose `toBrigadier()`); and every suggestion provider must be `SuggestionProviders.serverOnly(...)` or a registered `SerializableCustomSuggestion`. A `PermissionProviderCheck` evaluates only `PermissionCheck.check(PermissionSet)` - no source identity - so permission *nodes* (fabric-permissions-api/LuckPerms) cannot run inside `.requires` at all on 26.4. `ConfigCommand` therefore gates the tree with `CommandPermissionLevels.LEVEL_ALL` (always-pass, keeps the tree sync crash-free) and enforces `discord_voice_bridge.admin` at execute time via `Permissions.check(source, node, PermissionLevel.OWNERS)`, which preserves the documented LuckPerms-node-or-op-4 semantics.

## Diagnostics (audio)

All of it is INFO-level in `logs/latest.log`; run the server with `start-server-debug.bat`
(sets JDA + libdave to DEBUG) for the native E2EE lines. Server is live at `C:\dvc-server`.

Per-sender health (the first thing to read; every 5 s while senders are in the channel):
- `Audio health (N sender(s), speaking=, muted=, silent=, failing=): <id> pk=<rate>/s own=<ok>/<err>[ err=<code>] jda=<n> vol=<dB> pitch=<Hz> [STATE]`
  - `pk` = post-DAVE packet rate (a 20 ms sender does ~50/s; long-frame music bots fewer),
    `own` = our `DiscordMixer` opus decodes (this is what reaches the MC group),
    `jda` = frames JDA's own 20 ms decoder managed (0 for long-frame senders — expected),
    `vol` = 5 s average level dBFS (−45 and below is counted as muted/DTX),
    `pitch` = dominant pitch via autocorrelation (absent = unvoiced/music without a clear pitch),
    state = `SPEAKING` / `MUTED-DTX` / `SILENT Ns` / `+OPUS-ERR`.
- `Audio per-sender (opus-decoded / post-DAVE frames)` — 10 s window, drives the DAVE-recovery watchdog.
- `Audio first payload for user ...` — first 16 bytes per user per boot: `f8…`/`78…`-ish = opus,
  `ff…` = still an undecrypted DAVE/transport envelope (E2EE problem, not opus).
- `DaveSession.decrypt user ... in N b tail=…XFAFA -> true/false (out M b head=…)` — the E2EE result
  per decrypt: `true` + a `…fafa` tail = frame decrypted; `false` = libdave rejected it.
- `DaveSession: stripped N b of RTP padding for user ...` — the padding fix fired (see below).
- `DAVE session: dave protocolVersion=… decryptors=[…]` — the senders our E2EE session holds.
- Native libdave (DEBUG only): `no valid cryptor found` / `MISSING_KEY_RATCHET` (E2EE key gap),
  `frame is not encrypted and pass through is disabled` (plaintext sender without passthrough —
  covered by `LegacyAudioPassthrough` for configured `legacyUserIds`).

Playbook — a sender is silent in the MC group:
1. Read the `Audio health` line for that id. No line / `SILENT` → packets never arrive
   (not in the channel, muted in Discord, or transport). `pk>0` → keep reading.
2. `own=0/0` and DAVE `decrypt -> false` → E2EE layer. Check `DAVE session` (is the id in
   `decryptors`?), native `no valid cryptor`/`MISSING_KEY_RATCHET` (key-generation gap — the
   watchdog may restart JDA), or a missing `…fafa` tail (RTP padding — the tapper strips it,
   look for `stripped N b`).
3. `own=0/N` (packets arriving, our decoder rejecting) → opus layer: the `err=` code is
   `OPUS_BUFFER_TOO_SMALL` (frame > 120 ms — too long even for us), `OPUS_INVALID_PACKET`
   (corruption: check `first payload` for a `ff…` envelope leaking through) etc.
4. `own=N/M` with good `vol` but silence in MC → check the MC side: `Discord to MC: pushed N
   opus frames to T group member(s)` — `T=0` means nobody is in the bridge group.
5. A *working* sender goes silent mid-stream → regression: the watchdog logs
   `DAVE key-generation stuck … restarting JDA`.

## Build notes

- loom 1.19.3 (plugin id `net.fabricmc.fabric-loom`), Gradle 9.8.2 (wrapper committed), Java 25. No mappings line: 26.4 jars are pre-named with Mojang's official mappings.
- Versions: JDA 6.7.0, jdave (libdave) 0.1.8 (api + all 4 platform natives), SVC api 2.6.27, SVC fabric jar 2.6.27+26.4, fabric-api 0.169.3+26.4 (nested in the release jar so the `fabric` mod dependency is present), fabric-loader 0.20.1, fabric-permissions-api 0.7.2 (the release whose version matrix covers 26.1–26.4), sponge-mixin 0.17.5+mixin.0.8.7 (compileOnly, annotations only; must never end up in the jar).
- This artifact targets Minecraft 26.4 only. Cross-version support requires separate compatibility ports/builds because Minecraft, Fabric API, and SVC APIs and Java requirements vary by game version.
- Build:

```
$env:JAVA_HOME="<path to a JDK 25>"
.\gradlew.bat clean test build
```

On Linux/macOS: `./gradlew clean test build`.

- The `downloadSvc` task fetches `libs/voicechat-fabric-2.6.27+26.4.jar` from Modrinth. That jar is not redistributable and is gitignored; CI does the same fetch in `.github/workflows/ci.yml`.
- The release jar must be ~31 MB (shaded JDA 6.7.0 tree incl. Kotlin runtime/Tink + the 4 platform `libdave` natives + nested permissions jar). If it comes back tiny, something broke in the jar/remap wiring: check the `jar` task (folds `shadowJar` output) and the manifest `Fabric-Mapping-Namespace` (must be `official`).
- jdave relocation: `club.minnced.discord` → `discordvoicebridge.shaded.jdave` is declared **before** `club.minnced` → `discordvoicebridge.shaded.opusjava` (order matters: the specific prefix must win). The platform natives load from an absolute classpath path (`/natives/{os}/{arch}/dave.{ext}`) via `NativeLibraryLoader.class.getResourceAsStream`, so the relocation does not break them. `LegacyAudioPassthrough` references jdave classes only by type (`DaveSessionManager`, `DaveDecryptor`) and finds private fields by type, never by name, so the relocation cannot break it either.
- jdave loads `dave.dll` through the Java FFM API (`SymbolLookup.libraryLookup`), a restricted method: the server launch should pass `--enable-native-access=ALL-UNNAMED` (see `start-server.bat`) so it loads without the restricted-method warning.
- Mixin list lives in `discord_voice_bridge.mixins.json`; keep it in sync with `fabric.mod.json` and the classes. `compatibilityLevel` must be `JAVA_25`.
- When bumping Minecraft/SVC versions: verify every MC and SVC symbol against the new jars (javap), re-run `clean test build`, and re-check the release jar size.

## Paths

- Config at runtime: `config/discord_voice_bridge/discord_voice_bridge.json`
- Release jar: `build/libs/discord_voice_bridge-1.0.0.jar`
