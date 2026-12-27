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
- `database/` — `DatabaseManager` (HikariCP pool, schema migrations, repo holder) + 4 domain repos: `UserRepository`, `BeatmapRepository`, `ScoreRepository`, `RankingRepository`. Always call `db.users()`, `db.scores()`, etc. `SettingsRepository` reads the settings of the staff panel.
- `handlers/` — grouped by domain:
  - `auth/` (`OAuthHandler`)
  - `users/` (`MeHandler`, `UserHandler`, `UserScoresHandler`, `UserExtrasHandler`, `UserResponseBuilder`, `ProfileExtras`, `RelationshipsHandler`)
  - `scores/` (`ScoreHandler`, `SoloScoreHandler`)
  - `beatmaps/` (`BeatmapHandler`, `BeatmapPackHandler`, `BeatmapSocialHandler`)
  - `rooms/` (`RoomHandler`, `RoomResponseMapper`)
  - `chat/` (`ChatHandler`, `NotificationsHandler`)
  - `rankings/` (`RankingsHandler`, `SearchHandler`)
  - `system/` (`ContentHandler`, `MiscHandler`, `SystemStats`)
- `signalr/` — `MetadataHub`, `SpectatorHub`, `NotificationHub`, `MultiplayerHub` (+ `MultiplayerHubCodec`, `MultiplayerHubActions`), `WebSpectate`.
- `multiplayer/` — `MultiplayerManager`, `DailyChallengeService`.
- `plugin/` — `PluginHost` starts the PF4J jars in `PLUGINS_DIR` before Javalin is created; `plugin/api/**` is the public plugin interface (`pluginApiJar`): add to it, never move, rename or break it. `PluginFolder` exists in all three servers; keep the copies the same.
- `auth/`, `online/`, `calculators/`, `replay/`, `models/`.

## Hard Invariants & Cross-Repo Contracts
- **No nested HikariCP connections:** never call `db.getConnection()` inside an open connection/transaction block — pass the open `Connection` to helpers (prevents pool deadlock).
- **SignalR safety:** all WebSocket writes must be `synchronized`; shared lifecycle flags `volatile`; schedulers must use daemon threads and stop in `shutdown()`.
- **Shared MySQL (`bancho`):** same tables as `bancho.jar` (seeded from `bancho.jar/sql/base.sql`). `lazer.jar` adds `scores.lazer_score` and `score_pins` on startup if missing.
- **Server settings:** table `server_settings` belongs to `bancho.jar`; only read it. It is read at startup and every 30 seconds into `config.customization`, and wins over `.env`. The client mode is the exception: it needs a restart.
- **Restricted accounts:** resolve a player from a public address with `AuthService.publicUser(ctx, idOrName)`, never straight from the repository. It hides restricted accounts from everybody but themselves and staff.
- **Service keys (`STAFF_API_KEYS`):** let `koneko-web` write content and read `/api/v2/admin/system`. With the header `X-Acting-User` a request counts as that player, with only that player's rights; without a service key the header is ignored.
- **Anticheat:** not in this repo. It is the closed plugin `anticheat`, which creates its own tables. With `CLIENT_MODE=strict` every login is refused until a plugin offers a client check; keep it that way.
- **Ranked PP query:** always filter `m.status IN (1, 2)` (Ranked and Approved), clamp classic score to `Integer.MAX_VALUE`, and sync weighted PP to Redis sorted set `bjar:leaderboard:<mode>`.
- **Shared replays dir (`REPLAYS_DIR`):** bare LZMA frames matching `bancho.jar` / `koneko-web`.
- **Room API enum:** never return category `"realtime"` or status other than `"idle"`/`"playing"` to osu!(lazer); use `RoomResponseMapper.toApiCategory`.
