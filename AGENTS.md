# lazer.jar — Agent Guide

Java 25 + Gradle 9.0 + Javalin 7.2 backend providing osu!(lazer) API v2 (`/api/v2/*`), OAuth2, and SignalR hubs (`/signalr/metadata`, `/signalr/spectator`, `/signalr/multiplayer`, `/signalr/notifications`) for the OpenBancho ecosystem.

## Build, Test & Run (Windows PowerShell)
```powershell
.\gradlew.bat test shadowJar
java --enable-native-access=ALL-UNNAMED -Xms256m -Xmx1024m -jar build\libs\lazer-jar-1.0.0-all.jar
```
- `shadowJar` depends on `test`; unit tests must stay **100% offline** (no MySQL/Redis/network).
- Local default port: `http://localhost:8000` (configured via `.env`).

## Package Map (`src/main/java/com/osuserverlist/lazer/`)
- `App.java` — Javalin wiring, CORS, auth filter, route registration, shutdown hook.
- `config/` — `ServerConfig` (env loader).
- `database/` — `DatabaseManager` (HikariCP pool, schema migrations, repo holder) + 5 domain repos: `UserRepository`, `BeatmapRepository`, `ScoreRepository`, `RankingRepository`, `MatchmakingRepository`. Always call `db.users()`, `db.scores()`, etc. `SettingsRepository` reads the settings of the staff panel.
- `handlers/` — grouped by domain:
  - `auth/` (`OAuthHandler`, `SessionVerificationHandler`)
  - `users/` (`MeHandler`, `UserHandler`, `UserScoresHandler`, `UserExtrasHandler`, `UserResponseBuilder`, `ProfileExtras`, `RelationshipsHandler`)
  - `scores/` (`ScoreHandler`, `SoloScoreHandler`)
  - `beatmaps/` (`BeatmapHandler`, `BeatmapPackHandler`, `BeatmapSocialHandler`, `BeatmapSubmissionHandler`)
  - `rooms/` (`RoomHandler`, `RoomResponseMapper`)
  - `chat/` (`ChatHandler`, `NotificationsHandler`)
  - `rankings/` (`RankingsHandler`, `SearchHandler`)
  - `system/` (`ContentHandler`, `MiscHandler`, `SystemStats`, `ReportHandler`, `ScreenshotHandler`)
- `signalr/` — `MetadataHub`, `SpectatorHub`, `NotificationHub`, `MultiplayerHub` (+ `MultiplayerHubCodec`, `MultiplayerHubActions`), `WebSpectate`.
  - `Matchmaking` holds the queues, invitations and duels; `QuickPlayMatch` and `RankedPlayMatch` run one match each. The rules for points, damage and ratings are in `models/MatchmakingData`.
- `multiplayer/` — `MultiplayerManager`, `DailyChallengeService`, `RoomStore` (keeps playlists over a restart).
- `plugin/` — `PluginHost` starts the PF4J jars in `PLUGINS_DIR` before Javalin is created; `plugin/api/**` is the public plugin interface (`pluginApiJar`): add to it, never move, rename or break it. `PluginFolder` exists in all three servers; keep the copies the same.
- `auth/`, `online/`, `calculators/`, `replay/`, `models/`.

## Hard Invariants & Cross-Repo Contracts
- **No nested HikariCP connections:** never call `db.getConnection()` inside an open connection/transaction block — pass the open `Connection` to helpers (prevents pool deadlock).
- **SignalR safety:** all WebSocket writes must be `synchronized`; shared lifecycle flags `volatile`; schedulers must use daemon threads and stop in `shutdown()`.
- **Shared MySQL (`bancho`):** same tables as `bancho.jar` (seeded from `bancho.jar/sql/base.sql`). `lazer.jar` adds `scores.lazer_score`, `score_pins`, `lazer_rooms`, `lazer_room_scores` and `ranked_play_ratings` on startup if missing. A new table with a player in it also belongs in the list of `AccountDeletion` in `bancho.jar`.
- **Server settings:** table `server_settings` belongs to `bancho.jar`; only read it. It is read at startup and every 30 seconds into `config.customization`, and wins over `.env`. The client mode is the exception: it needs a restart.
- **pp systems:** `calculators/PpSystem`, `PpPlay`, `RosuPp`, `Rosu2025Pp`, `NativePp` and `OppaiPp` are the same files as in `bancho.jar` (`modules/calculations/`), with the same library versions: change both. Staff choose the active one on the website; it is in `server_settings`, row `performance`, and the event `pp_system` announces a change. `PerformanceCalculator.difficultyAttributes` always uses osu-native.
- **Restricted accounts:** resolve a player from a public address with `AuthService.publicUser(ctx, idOrName)`, never straight from the repository. It hides restricted accounts from everybody but themselves and staff.
- **Service keys (`STAFF_API_KEYS`):** let `koneko-web` write content and read `/api/v2/admin/system`. With the header `X-Acting-User` a request counts as that player, with only that player's rights; without a service key the header is ignored.
- **Anticheat:** not in this repo. It is the closed plugin `anticheat`, which creates its own tables. With `CLIENT_MODE=strict` every login is refused until a plugin offers a client check; keep it that way.
- **Ranked PP query:** always filter `m.status IN (1, 2)` (Ranked and Approved), clamp classic score to `Integer.MAX_VALUE`, and sync weighted PP to Redis sorted set `bjar:leaderboard:<mode>`.
- **Shared replays dir (`REPLAYS_DIR`):** bare LZMA frames matching `bancho.jar` / `koneko-web`.
- **Matchmaking:** everything that touches a match holds the lock of `Matchmaking`. Its rooms have a `matchState` and no host, and are entered and left over the hub only (`MultiplayerManager.isPartOfMatch`). The ids in `MatchmakingData.POOLS` are saved with the ratings: never change them.
- **401 logs the game out:** answer a request that is merely not allowed with 403 or 422.
- **Map uploads (`BANCHO_URL`):** `lazer.jar` only checks the login and hands the files to `bancho.jar`, which owns the maps.
- **Room API enum:** never return category `"realtime"` or status other than `"idle"`/`"playing"` to osu!(lazer); use `RoomResponseMapper.toApiCategory`.
