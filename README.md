# lazer.jar

> Not affiliated with osu! or ppy Pty Ltd.  
> All rights belong to their respective owners.

`lazer.jar` is a lightweight, high-performance osu!(lazer) API server and backend designed to work seamlessly within the `bancho.jar` server ecosystem.

---

## Features

- [x] **OAuth2 Authentication** (`/oauth/token`, `/api/v2/oauth/token`)
- [x] **Sign-up inside the game** (`/users`, handed on to `bancho.jar` at `BANCHO_URL`)
- [x] **API v2 Endpoints**
  - [x] Current user info & stats (`/api/v2/me`)
  - [x] User profiles, stats, and rankings (`/api/v2/users/{id}`)
  - [x] User scores (Best, Recent, First) (`/api/v2/users/{id}/scores/{type}`)
  - [x] Beatmap sets & beatmaps lookup (`/api/v2/beatmapsets/{id}`)
- [x] **Solo Score Submission**
  - [x] Score token creation & submission (`/api/v2/beatmaps/{id}/solo/scores`)
  - [x] Leaderboards & beatmap scores (`/api/v2/beatmaps/{id}/scores`)
  - [x] PP Calculation & accuracy parsing
  - [x] Seamless compatibility with stable scores (Classic mod injection)
- [x] **Social & Chat**
  - [x] Friends & Relationships (`/api/v2/friends`)
  - [x] Chat channels & messaging
  - [x] Notifications & presence polling
- [x] **Beatmap Mirror & Direct**
  - [x] Beatmap listing search (`/api/v2/beatmapsets/search`) with status & category mapping
  - [x] Direct beatmap download redirect (`/api/v2/beatmapsets/{id}/download`, `/d/{id}`)
  - [x] Fallback to local database for search and metadata lookup
- [x] **Ecosystem Integration**
  - [x] Shared MySQL database with `bancho.jar`
  - [x] Shared Redis cache / token management
  - [x] CORS enabled for web clients

---

## Roadmap

### 1. Real-time SignalR Hubs (WebSockets)
- [x] **Metadata Hub** (`/signalr/metadata`): who is online and what they are doing, daily challenge
- [x] **Spectator Hub** (`/signalr/spectator`): live frames, also the source of the stored replays
- [x] **Notification Hub** (`/signalr/notifications`): chat messages and notifications without polling
- [x] **Multiplayer Hub** (`/signalr/multiplayer`)
  - [x] Head-to-Head & Team-VS rooms, queue modes, countdowns, kick, invite
  - [x] Quick play: up to 8 players, 5 rounds, points per place
  - [x] Ranked play: 1 against 1 with cards, life and a rating per mode, plus duels that leave the rating alone

Quick play and ranked play pick their maps from the ranked and approved ones in the table `maps` (30 seconds to 5 minutes long), around the
difficulty the players are used to. A mode is only offered once there are 20 of them.

---

### 2. Multiplayer & Playlists REST API
- [x] **Rooms** (`/api/v2/rooms`): listing, creation, passwords, joining & leaving
- [x] **Playlists**: several maps, attempts, leaderboards, single scores. They outlive a restart (tables `lazer_rooms`, `lazer_room_scores`)
- [x] History of finished live matches, together with those of stable (`/api/v1/get_matches` of `bancho.jar`)

---

### 3. Replay Storage & Scoring
- [x] **Replay File Serving** (`/api/v2/scores/{score_id}/download`)
  - [x] Storing `.osr` files on disk (`data/replays/{id}.osr`, built from spectator frames; S3 not supported)
  - [x] Streaming replay files to client for leaderboard replay viewing (+ replay view counter)
- [x] **Beatmap favourites, ratings & tag voting** (`/beatmapsets/{id}/favourites|ratings`, `/me/beatmapset-favourites`, `/tags`, `/beatmaps/{id}/tags/{tag}`)
- [x] **Score pins** (`/api/v2/score-pins/{id}` PUT/DELETE/reorder, `/users/{id}/scores/pinned`)
- [x] **Beatmap attributes** (`POST /api/v2/beatmaps/{id}/attributes`, star rating + osu! skill breakdown)
- [x] **Score lookup** (`/api/v2/scores/{id}`, `/scores/{ruleset}/{id}`, `/beatmaps/{id}/scores/users/{user_id}[/all]`)
- [x] **Ruleset Simulation Expansion**
  - [x] osu!standard replay simulation & hit validation
  - [x] osu!taiko, osu!catch and osu!mania replays: the replay check of `bancho.jar`, for staff on the score page
- [x] **Custom Mod Modifiers**
  - [x] Difficulty Adjust (CS/AR/OD/HP custom overrides) — mod settings are passed to the native PP calculator
  - [x] Rate Adjust (speed_change on DT/HT) — same, also used by `POST /beatmaps/{id}/attributes`

---

### 4. User Profiles & Social Expansion
- [x] **Profile Customization**
  - [x] Bio page (`PUT /api/v2/users/{id}/page`; banners come from the shared DB)
  - [x] Badges (custom badge from the shared DB, more from plugins)
  - [x] Teams (the clans of `bancho.jar`) on every user, `/api/v2/teams/{id}[/{ruleset}]`, `/api/v2/rankings/{ruleset}/team`
  - [x] User statistics history graphs (rank history snapshots, monthly playcounts)
- [x] **Profile extras** (`/users/{id}/recent_activity`, `/beatmapsets/{type}` favourite/most_played/ranked/loved/pending/graveyard, `/beatmaps-passed`)
- [x] **Comments System** (`/api/v2/comments`)
  - [x] Beatmapset & score comments posting (edit, soft delete, replies)
  - [x] Comment upvotes and pinned comments (`POST`/`DELETE /api/v2/comments/{id}/pin`, staff)
  - [x] The website comments for a player with a service key (`STAFF_API_KEYS`) and `X-Acting-User: <id>`
- [x] **Beatmap Discussions & Mapping**
  - [x] Uploading and updating own maps from the editor (`/beatmap-submission/*`, handed on to `bancho.jar` at `BANCHO_URL`)
  - [x] Mapping modding discussions (`/api/v2/beatmapsets/discussions`)
  - [x] Kudosu, given once per post by the mapper or staff

---

### 5. Tournaments & Client Verification
- [x] Two-factor codes for logins and sessions (`/api/v2/session/verify`), shared with the website
- [x] Reports to the staff (`/api/v2/reports`) and screenshots (`/api/v2/screenshots`, kept in `SCREENSHOTS_DIR`)
- [ ] **Client Security & Anticheat Token**
  - [ ] Hardware ID / client verification integration (aligned with `ClientVerificationHandler`)
  - [x] Oldest version of jarsu that may log in (staff panel, Settings)
- [x] **Tournament Infrastructure**: brackets and live scores for streams are in `bancho.jar` (`/api/v1/tournaments`)

---

### 6. Beatmap Packs & Daily Challenges
- [x] **Beatmap Packs** (`/api/v2/beatmaps/packs`)
  - [x] Pack categories (standard, featured_artist, tournament, loved, chart, theme, artist; staff `PUT`/`DELETE`)
  - [x] Spotlights: a `chart` pack with a first and a last day gets a ranking (`/api/v2/spotlights`, `/api/v2/rankings/{ruleset}/charts`)
  - [x] Direct pack archive downloading (`/beatmaps/packs/{tag}/download` redirects to the configured archive URL)
- [x] **Daily Challenge**
  - [x] Daily featured beatmap selection (`GET/PUT /api/v2/daily-challenge`, staff schedule per UTC day; room auto-created)
  - [x] Past challenges and their leaderboards (`/api/v2/daily-challenge/days`, `/api/v2/daily-challenge/{date}/scores`)
  - [x] Streaks on the profile

---

### 7. Documentation & Platform Services
- [x] **Changelog & News**
  - [x] News articles listing (`/api/v2/news?year=&page=`, staff `PUT`/`DELETE`)
  - [x] Server build changelog stream (`/api/v2/changelog?stream=`, staff `PUT`/`DELETE`)
- [x] **Wiki**
  - [x] Main page, help centre and rules are built in until staff write their own
  - [x] Server rules, FAQ, and tutorials (`/api/v2/wiki/{locale}` lists the pages, `/api/v2/wiki/{locale}/{path}`, staff `PUT`/`DELETE /api/v2/wiki`)

---

## Requirements

- **Java 25** (or compatible toolchain)
- **MySQL 8.0+** / MariaDB (shared with `bancho.jar`)
- **Redis**

---

## Configuration

Copy `.env.example` to `.env` and fill in your configuration:

```bash
cp .env.example .env
```

### Environment Variables

```env
PORT=8000
LEVEL=DEV
DOMAIN=localhost:8000
# Domain of the website and of bancho.jar, which serves the pictures of players. Empty: DOMAIN without "lazer."
SITE_DOMAIN=

DB_HOST=localhost
DB_USER=bancho
DB_PASS=changeme
DB_NAME=bancho
DB_PORT=3306
DB_TIMEZONE=UTC

REDIS_HOST=localhost
REDIS_PORT=6379
REDIS_PASS=
REDIS_DB=0

OSU_API_KEY=your_osu_api_key_here
DIRECT_SEARCH=https://osu.direct/api/search
```

---

## Building & Running

### Build Shadow JAR

```bash
./gradlew shadowJar
```

The compiled fat JAR will be generated in `build/libs/lazer-jar-1.0.0-all.jar`.

### Run

```bash
java -jar build/libs/lazer-jar-1.0.0-all.jar
```

Or via Gradle:

```bash
./gradlew run
```
