# BGG Game Selector API

A REST API for filtering, selecting, and recommending board games from BoardGameGeek (BGG). Caches game data to minimize API calls and runs within AWS free-tier limits.

**v3** is a full rewrite in Scala 3 targeting GraalVM native-image for Lambda deployment. The previous Python implementation is preserved on the [`python-v2`](../../tree/python-v2) branch for reference.

## v3 vs v2

| | v2 (Python) | v3 (Scala) |
|---|---|---|
| Runtime | Python 3.11, Flask | Scala 3.3 LTS, Tapir + Ox |
| Lambda packaging | Docker container (~250 MB) | GraalVM native binary (~30 MB) |
| Cold start | ~3-5 s | ~200-400 ms |
| Concurrency model | WSGI (single-threaded per request) | Structured concurrency (Ox) |
| Type safety | Runtime checks | Compile-time (opaque types, exhaustive matching) |

## Prerequisites

**BGG API Access Token**: BoardGameGeek requires authentication for all API endpoints (since December 2024).

1. Register at [BoardGameGeek API Documentation](https://boardgamegeek.com/wiki/page/BGG_XML_API2)
2. Apply for XML API 2 access and receive your token
3. Set `BGG_ACCESS_TOKEN=your_token_here` in your environment

**Build tools**: JDK 21+, sbt (installed automatically via `project/build.properties`)

## Quick Start

```bash
# Local dev with SQLite cache
export BGG_ACCESS_TOKEN=your_token_here
export CACHE_BACKEND=sqlite
make run

# Run tests
make test

# Format code
make format
```

The server starts on `http://localhost:8080`. Use `CACHE_BACKEND=memory` for ephemeral cache (useful for tests).

## Architecture

```
              POST /prefetch
Client ──────────────────────────────────────────────────────┐
  │                                                          v
  │ GET /collection, /geeklist, /recommendations   ┌─────────────────┐
  v                                                │ Step Functions   │
┌─────────────────────────┐                        │ (STANDARD)       │
│  API Lambda             │                        └────────┬────────┘
│  (Tapir + Netty Sync)   │                                 │
│  GraalVM native binary  │         ┌───────────────────────┼──────────────┐
└───────────┬─────────────┘         │                       │              │
            │                  CollectionFetch         PlaysFetchPage   GameFetch
            v                  (ID resolution)        (page loop)      (batched)
┌─────────────────────────┐         │                       │              │
│  BGG XML API            │ <───────┴───────────────────────┴──────────────┘
│  (v1 geeklists, v2 all) │
└───────────┬─────────────┘
            │
            v
┌───────────────────────────────────────────┐
│  DynamoDB (prod) / SQLite (local)         │
│  ├─ Game Cache (7 day TTL)                │
│  ├─ Plays Cache (chunked, incremental)    │
│  ├─ Vector Store (game embeddings)        │
│  └─ Prefetch Status (per-status TTLs)     │
└───────────────────────────────────────────┘
```

### Caching Strategy

- **Game Cache**: Individual game details cached for 7 days. Fetches from BGG on miss.
- **Plays Cache**: Chunked per-page storage with incremental updates. Only fetches new plays since the last cached play ID.
- **Vector Store**: Game feature vectors for the recommendation engine. Updated on cache writes when the game has enough ratings.
- **Prefetch Status**: Tracks async BGG fetch jobs with per-status TTLs. Avoids the API Gateway 29s timeout on slow BGG responses.

### Recommendation Engine

v3 adds a vector-based recommendation system:
1. Each game is vectorized across mechanics, categories, and numeric features
2. User's taste vector is built from their collection
3. Cosine similarity scores candidate games against the taste vector
4. Results are filtered using the same header-based filters as collection endpoints

### Finding guides

The `GuideCrawl` Lambda looks for the rulebook and a how-to-play video of the games in the game cache, most rated first, every four hours. It searches up to 5 games a day (template parameter `GuidesDailyLimit`; `0` turns it off), and only once its Anthropic API key is stored.

The key lives in Secrets Manager, in the secret `<env>/anthropic-api-key` that the stack makes empty. The crawler reads it each time it starts, so the key never appears in the template, the deploy command or the function's settings. Store it once:

```bash
aws secretsmanager put-secret-value --secret-id production/anthropic-api-key --secret-string <key>
```

Until then, or if the secret can't be read, the crawler logs that it has no key and does nothing. The secret is kept if the stack is deleted.

For each game it takes a video from BGG if one of the newest 15 there is an English lesson (by BGG's title and language, and by YouTube's own title, since BGG's may be a translation), then asks Claude to search the web for whatever is missing (about 5 to 7 US cents a game). A link that doesn't open is dropped. When the rulebook found doesn't open or isn't a PDF, it searches once more for a PDF, keeping a page only if no PDF turns up. The rest are stored in the `bgg-game-guides` table, and **every one waits for review** before players see it. The crawler records whether it was sure of each link (`*_confident`): a rulebook PDF for this edition on a trusted site (`guides.trustedHosts`), or a video whose title says it teaches the game (not a spin-off such as "Azul Mini", nor a lesson that adds expansions). Videos from channels in `guides.blockedVideoChannels`, such as AI-narrated ones, are never offered, and YouTube addresses are stored as plain `watch?v=` links. With `GUIDES_AUTO_PUBLISH` (template parameter `GuidesAutoPublish`) set to `true`, links it is sure of are published at once instead.

| Status | Published | Meaning |
|--------|-----------|---------|
| `live` | yes | Approved by a person, or published by the crawler with auto-publishing on |
| `review` | no | Waits for someone to decide |
| `pinned` | yes | Set by hand: never replaced |
| `rejected` | no | Set by hand: never offered again |

To review a link, change `rulebook_status` or `video_status` in the table to `live`, `pinned` or `rejected`, correcting the matching `_url` if need be. Leave `_found_url` alone: it is the address as the crawler found it, and is how a correction is told apart from a link that was right first time. A game is searched again after a year, after four months if no rulebook was found, or after a week if the search failed.

### Play cards

The same Lambda can also make a **play card** from a published rulebook: a quick reference for people who know the game. Wherever the rulebook allows, it explains the turn order (named sequences of steps, with who acts, conditions, options to choose from and steps done in any order), the rules needed mid-game, and what the game's symbols mean, plus the goal, game end, rules people often forget, and brief setup and scoring. Each line gives the rulebook page it comes from. Claude follows the rulebook's own quick reference when it has one. It makes up to 5 cards a day (`PLAY_CARDS_DAILY_LIMIT`, template parameter `PlayCardsDailyLimit`; `0` turns it off), with the same stored key.

Each run first collects the cards of batches that have finished, then sends one [Message Batches](https://platform.claude.com/docs/en/build-with-claude/batch-processing) request for games whose published rulebook is a PDF and has no card yet. Claude Opus 5.5 reads the PDF from its address, at the batch discount: about 5 to 25 US cents a card, depending on the rulebook's length. A batch can take up to a day.

Each card is kept as Claude first wrote it (`card_first_json`); correct `card_json` only. A new card waits for review: set `card_status` to `live` or `pinned` to publish it, or `rejected` to keep it back. A published card is only shown beside the rulebook it was made from (`card_rulebook_url`), and a new card is made when the published rulebook changes, unless the old one is `pinned`. A card that failed (`card_state` `failed`, with `card_reason`) is tried again after 30 days. `card_json` holds the card itself and can be corrected by hand.

### Right first time

Each crawl run's result ends with a tally of everything reviewed so far: `reviewed.sure` and `reviewed.unsure` for links the crawler was and wasn't sure of, and `reviewed.cards`, each as how many were reviewed and how many were right first time. A link is right first time when it was published at the address the crawler found; a card when it was published as Claude wrote it. Corrected or rejected counts as wrong, and anything still waiting for review is left out. Once `sure` is right nearly every time, `GuidesAutoPublish` can be turned on; read the tally from runs before that, as auto-published links count as right.

## API Endpoints

### GET /health

Returns service status and cache backend.

### GET /collection/:username

Games from a BGG user's collection, filtered via headers. Each game also carries:

- `lastmodified`: when the game entered the user's collection (`YYYY-MM-DD`, or `null`).
- `owned_expansions`: how many expansions for this game the user owns. Counted across the whole collection, so it is correct even when expansions are filtered out of the response. Expansions cached before the `expands` field existed count as expanding nothing until their cache entry refreshes (7 days).

### GET /geeklist/:id

Games from a BGG GeekList, filtered via headers.

### GET /game/:id

Fetch a single game by BGG ID. Returns from cache if available, otherwise fetches from BGG.

**Request:**
```
GET /game/174430
```

**Response (200):**
```json
{
  "id": 174430,
  "name": "Gloomhaven",
  "yearpublished": 2017,
  "minplayers": 1,
  "maxplayers": 4,
  "minplaytime": 60,
  "maxplaytime": 120,
  "playingtime": 120,
  "image": "https://cf.geekdo-images.com/sZYp_3BTDGjh2unaZfZmuA__original/img/...",
  "thumbnail": "https://cf.geekdo-images.com/sZYp_3BTDGjh2unaZfZmuA__thumb/img/...",
  "expansion": false,
  "expands": [],
  "expansion_ids": [228060, 239188],
  "mechanics": ["Action Queue", "Campaign / Battle Card Driven", "Hand Management"],
  "categories": ["Adventure", "Exploration", "Fantasy", "Fighting"],
  "stats": {
    "average": 8.2536,
    "averageweight": 3.8637,
    "usersrated": 58000
  },
  "suggested_players": {
    "2": {"results": {"best": 500, "recommended": 800, "not_recommended": 50}},
    "3": {"results": {"best": 900, "recommended": 400, "not_recommended": 20}}
  }
}
```

`expands` lists the base game ids an expansion expands (empty for a base game). `expansion_ids` lists every expansion BGG knows for the game; it is `null` on a game cached before the field existed, until its cache entry refreshes.

Two longer fields, `description` (plain text) and `publishers` (a list of names), are left out of every response unless named in `Bgg-Field-Whitelist`. This endpoint refetches a game cached before they existed when either is asked for; list endpoints return `null` for such a game until its cache entry refreshes.

Asking a list endpoint for these fields on thousands of games can exceed Lambda's 6 MB response limit, which returns an error. With every other field included, about 6,000 games is the most that fits; for larger lists, request fewer fields.

**Error (404):**
```json
{"error": "Game 99999 not found"}
```

### GET /game/:id/expansions

Every expansion BGG lists for the game, as full game records sorted by name; `[]` when it has none. Filter fields with `Bgg-Field-Whitelist`. Uncached expansions are fetched from BGG in batches of 20, so a large family is slow on first request. A base game cached before `expansion_ids` existed is refetched from BGG and its cache entry replaced. Returns 404 when the game is not found.

### GET /game/:id/guides

Links to the game's rulebook and to a video teaching it, and a [play card](#play-cards) made from the rulebook, each `null` until one is published:

```json
{
  "rulebook": {"url": "https://example.com/rules.pdf", "source": "publisher", "detail": "2nd edition"},
  "how_to_play": {"url": "https://www.youtube.com/watch?v=...", "source": "Channel", "detail": "How to Play ..."},
  "play_card": {
    "edition": "2nd edition", "players": "2-4", "goal": "...",
    "game_end": {"text": "...", "page": 12},
    "setup": [{"text": "...", "page": 3}],
    "turn_summary": "...",
    "phases": [{"name": "Action phase", "steps": [{"text": "...", "page": 8}]}],
    "scoring": [...], "often_forgotten": [...], "uncertain": ["..."]
  }
}
```

A rulebook's `source` is `publisher`, `distributor_or_designer`, `known_rules_host` or `none`, and its `detail` the edition; a video's are its channel and title. Either can be `null`. Asking never starts a search: see [Finding guides](#finding-guides).

### GET /hot

Trending games from BGG's hotness list.

### GET /plays/:username

Play history for a BGG user, grouped by game. Includes metadata indicating whether the plays fetch is still in progress.

### GET /search/:query

Search BGG for games by name (minimum 3 characters). Returns up to 20 games: exact title matches first, then the rest by number of ratings. Filter fields with `Bgg-Field-Whitelist`. BGG's matches are cached for a day. Less likely matches are left out when BGG is slow to return them.

### POST /prefetch

Starts an async prefetch via Step Functions. Returns immediately so the frontend doesn't block.

```json
{"source_type": "collection", "source_id": "username"}
```

### GET /prefetch/status/:sourceType/:sourceId

Poll prefetch job status: `pending` | `processing` | `completed` | `not_found` | `failed`

### POST /recommendations/from-games

Get game recommendations based on a set of game IDs.

```json
{"gameIds": [174430, 167791], "limit": 10, "excludeIds": []}
```

### GET /recommendations/schema

Returns the vector schema (dimensions, mechanic/category vocabulary).

### GET /cors-proxy/:b64url

Proxies an image URL (base64url-encoded) with immutable cache headers. Used by the frontend for BGG thumbnails.

### GET /cors-proxy/game/:id and /cors-proxy/game/:id/thumbnail

Redirects (302) to the `/cors-proxy/:b64url` URL for the game's image or thumbnail. Falls back to the other variant if the requested one is missing. Returns 404 for an unknown game or one with no image, and 400 for an ID that isn't a number. The redirect is cached for 30 days.

## Filter Headers

All collection/geeklist endpoints accept filtering via HTTP headers:

| Header | Type | Description |
|--------|------|-------------|
| `Bgg-Filter-Player-Count` | int | Number of players |
| `Bgg-Filter-Min-Duration` | int | Minimum duration (minutes) |
| `Bgg-Filter-Max-Duration` | int | Maximum duration (minutes) |
| `Bgg-Filter-Complexity` | float | Target complexity (1-5); matches within +/-1 |
| `Bgg-Filter-Min-Rating` | float | Minimum BGG rating |
| `Bgg-Filter-Mechanic` | string | Required mechanic(s), comma-separated |
| `Bgg-Filter-Using-Recommended-Players` | bool | Use community player count recommendations (default: true) |
| `Bgg-Include-Expansions` | bool | Include expansions (default: false) |
| `Bgg-Field-Whitelist` | string | Comma-separated fields to return |

## Configuration

All config is via environment variables (with defaults in `application.conf`):

| Variable | Default | Description |
|----------|---------|-------------|
| `BGG_ACCESS_TOKEN` | *(required)* | BGG API access token |
| `CACHE_BACKEND` | `dynamodb` | `dynamodb`, `sqlite`, or `memory` |
| `BGG_TIMEOUT` | `60` | BGG API timeout (seconds) |
| `BGG_RETRIES` | `6` | BGG API retry attempts |
| `BGG_RETRY_DELAY` | `10` | Delay between retries (seconds) |
| `REQUEST_CACHE_DURATION` | `86400` | Request cache TTL (seconds) |
| `GAME_CACHE_DURATION` | `604800` | Game cache TTL (seconds) |
| `VECTOR_MIN_RATINGS` | `100` | Min ratings for vectorization |
| `AWS_REGION` | `us-east-1` | AWS region |
| `PREFETCH_STATE_MACHINE_ARN` | *(required in prod)* | Step Functions state machine ARN for prefetch |
| `ANTHROPIC_API_KEY` | *(empty)* | Anthropic API key for local runs; wins over the secret |
| `ANTHROPIC_KEY_SECRET_ID` | *(empty)* | Secrets Manager secret holding the key, read when `ANTHROPIC_API_KEY` is empty |
| `GUIDES_DAILY_LIMIT` | `0` | Most games to search for guides in a day; `0` turns it off (the template sets 5) |
| `PLAY_CARDS_DAILY_LIMIT` | `0` | Most play cards to ask for in a day; `0` turns them off (the template sets 5) |
| `GUIDES_AUTO_PUBLISH` | `false` | Publish links the crawler is sure of without review; `false` holds every link for a person |
| `SERVER_HOST` | `0.0.0.0` | Server bind host |
| `SERVER_PORT` | `8080` | Server bind port |

## Development

```bash
make compile    # Compile
make test       # Run all tests
make format     # scalafmt
make lint       # Check formatting
make assembly   # Build fat jar
make run        # Run locally (fat jar, JVM mode)
```

### Tech Stack

- **Scala 3.3 LTS** on JDK 21
- **Tapir** — type-safe endpoint definitions with Netty sync server
- **Ox** — structured concurrency (direct style, no IO monad)
- **sttp client4** — synchronous HTTP client for BGG API
- **Circe** — JSON codec derivation
- **scala-xml** — BGG XML API parsing
- **AWS SDK v2** — DynamoDB, Step Functions (url-connection-client for GraalVM compatibility)
- **SQLite** — local dev/test cache backend
- **ScalaTest + ScalaMock** — testing

### Running Tests

```bash
# All tests
make test

# Specific suite
sbt "testOnly bgg.routes.ApiEndpointsSpec"

# With coverage
sbt coverage test coverageReport
```

## Deployment

### Building the Native Image

```bash
make native
```

This runs the Docker-based GraalVM build (`deployment/Dockerfile.native`) and produces `deployment/bgg-api-native.zip` — a single `bootstrap` binary for Lambda custom runtime (provided.al2023).

### Deploying to AWS

```bash
sam deploy \
  --template-file deployment/serverless-template.yaml \
  --stack-name bgg-game-selector-api \
  --capabilities CAPABILITY_IAM \
  --region us-east-1 \
  --parameter-overrides \
    EnvironmentName=production \
    BggAccessToken="your-token-here" \
  --resolve-s3 \
  --no-confirm-changeset
```

The SAM template provisions:
- API Gateway (rate-limited, CloudWatch logging)
- API Lambda (native binary, 512 MB, 30s timeout)
- Step Functions state machine (STANDARD, orchestrates prefetch)
- 5 worker Lambdas (CollectionFetch, PlaysFetchPage, GameFetch, BatchPreparer, StatusUpdater)
- GuideCrawl Lambda (5 guide searches and 5 play cards a day; idle until the Anthropic key is stored)
- Secrets Manager secret `<env>/anthropic-api-key` (made empty, kept on stack delete)
- DynamoDB tables (PAY_PER_REQUEST, TTL-enabled)
- EventBridge rule (weekly hot list warm)
- CloudWatch alarms for free-tier monitoring

### Cost

Designed for AWS free-tier. At typical hobby usage (~1,000 requests/day) the monthly cost is $0. DynamoDB on-demand pricing + automatic TTL means zero cost when idle.

## Previous Versions

The Python v2 codebase is on the [`python-v2`](../../tree/python-v2) branch. It is no longer maintained but serves as reference for the API contract and caching strategy that v3 preserves.
