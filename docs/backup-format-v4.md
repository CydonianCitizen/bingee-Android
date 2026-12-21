# Bingee Backup Format v4 (Minimal Portable Contract)

Backup v4 is a platform-independent, uncompressed UTF-8 JSON contract (`.json`, `application/json`)
designed to back up and restore **only user-owned personal data** across Bingee Android and future
Bingee iOS implementations without storing recoverable TMDB metadata, app preferences, caches,
Room internal IDs, or credentials.

## 1. File Format & Encoding

- **Encoding**: strict UTF-8 (invalid byte sequences MUST be rejected; no BOM emitted).
- **Formatting**: compact JSON without unnecessary whitespace on export; decoders MUST accept any
  valid RFC 8259 JSON whitespace.
- **Compression / Packaging**: NONE (uncompressed `.json` only; no gzip, ZIP, ZIP64, segmentation,
  or separate manifest).
- **Strict JSON**: RFC 8259 strict syntax only (no comments, trailing commas, unquoted keys,
  `NaN`/`Infinity`, or trailing tokens after the root object).
- **Duplicate property names**: REJECTED at every object level (including inside skipped unknown
  objects).

## 2. Top-Level Structure

| Field | Required | Type | Range / Constraint | Omitted Semantics |
|---|---|---|---|---|
| `formatId` | Yes | `string` | Constant `"bingee-backup"` | N/A |
| `schemaVersion` | Yes | `integer` | Constant `4` | N/A |
| `exportedAt` | Yes | `string` | Strict RFC 3339 UTC timestamp | N/A |
| `movies` | Yes | `array` | Array of Movie objects | N/A |
| `series` | Yes | `array` | Array of Series objects | N/A |

Media type is implicit in the collection (`movies` vs `series`). Root properties may appear in any
order on input; canonical export emits `formatId`, `schemaVersion`, `exportedAt`, `movies`, `series`.

## 3. Object Contracts

### 3.1 Movie (`movies[]`)

| Field | Required | Type | Range / Constraint | Omitted Semantics |
|---|---|---|---|---|
| `tmdbId` | Yes | `integer` | `1..9007199254740991` ($2^{53} - 1$) | N/A |
| `title` | Yes | `string` | Non-blank (`trim().isNotEmpty()`), `1..8192` chars | N/A |
| `tmdbAliases` | No | array of distinct TMDB IDs | Same bounds as `tmdbId` | No aliases |
| `year` | No | `integer` | `1..9999` | Release year unknown |
| `addedAt` | No | `string` | RFC 3339 UTC timestamp | Not in library (out-of-library personal item) |
| `favorite` | No | `boolean` | `true` or `false` (export omits `false`) | `false` (not favorite) |
| `favoriteAddedAt` | No | `string` | RFC 3339 UTC timestamp; requires `favorite == true` | Favorite timestamp unknown |
| `watchedAt` | No | `string` | RFC 3339 UTC timestamp | Movie not marked watched |
| `watchedDate` | No | `string` | ISO `YYYY-MM-DD`; requires `watchedAt != null` | No manual viewing date |
| `rating` | No | `object` | Rating object (§3.4) | Unrated |

**Invariants**:
- Absent optional fields MUST be omitted rather than serialized as `null`. Explicit `null` values
  for defined properties are rejected (`INVALID_STRUCTURE`).
- Every movie MUST carry at least one personal datum:
  `addedAt != null || favorite == true || watchedAt != null || rating != null`.
- `favoriteAddedAt` MUST NOT be present unless `favorite == true`.
- `watchedDate` MUST NOT be present unless `watchedAt != null`.

### 3.2 Series (`series[]`)

| Field | Required | Type | Range / Constraint | Omitted Semantics |
|---|---|---|---|---|
| `tmdbId` | Yes | `integer` | `1..9007199254740991` ($2^{53} - 1$) | N/A |
| `title` | Yes | `string` | Non-blank, `1..8192` chars | N/A |
| `tmdbAliases` | No | array of distinct TMDB IDs | Same bounds as `tmdbId` | No aliases |
| `year` | No | `integer` | `1..9999` | First-air year unknown |
| `addedAt` | No | `string` | RFC 3339 UTC timestamp | Not in library |
| `favorite` | No | `boolean` | `true` or `false` (export omits `false`) | `false` |
| `favoriteAddedAt` | No | `string` | RFC 3339 UTC timestamp; requires `favorite == true` | Favorite timestamp unknown |
| `completedAt` | No | `string` | RFC 3339 UTC timestamp (explicit completion) | Not explicitly completed |
| `watchedDate` | No | `string` | ISO `YYYY-MM-DD`; requires `completedAt != null` | No manual completion date |
| `abandoned` | No | `boolean` | `true` or `false` (export omits `false`); `true` requires `addedAt != null` | `false` (not abandoned) |
| `rating` | No | `object` | Rating object (§3.4) | Unrated |
| `watchedEpisodes` | No | `array` | Array of WatchedEpisode objects (export omits when empty) | Empty array `[]` |

**Invariants**:
- Every series MUST carry at least one personal datum:
  `addedAt != null || favorite == true || completedAt != null || abandoned == true || rating != null || watchedEpisodes.isNotEmpty()`.
- `favoriteAddedAt` requires `favorite == true`.
- `watchedDate` requires `completedAt != null`.
- `abandoned == true` requires `addedAt != null` (abandoned state applies only to library titles).

### 3.3 Watched Episode (`series[].watchedEpisodes[]`)

| Field | Required | Type | Range / Constraint | Omitted Semantics |
|---|---|---|---|---|
| `tmdbId` | Yes | `integer` | `1..9007199254740991` ($2^{53} - 1$) | N/A |
| `season` | Yes | `integer` | `0..2147483647` (`0` = Specials) | N/A |
| `episode` | Yes | `integer` | `1..2147483647` | N/A |
| `watchedAt` | Yes | `string` | RFC 3339 UTC timestamp | N/A |

Only **watched** episodes are exported. Season 0 (Specials) is natively supported.

### 3.4 Rating (`movie.rating` / `series.rating`)

| Field | Required | Type | Range / Constraint | Omitted Semantics |
|---|---|---|---|---|
| `value` | Yes | `integer` | `1..10` | N/A |
| `ratedAt` | Yes | `string` | RFC 3339 UTC timestamp | N/A |
| `updatedAt` | No | `string` | RFC 3339 UTC timestamp; MUST satisfy `updatedAt >= ratedAt` | Equals `ratedAt` |

Export omits `updatedAt` when `updatedAt == ratedAt`, avoiding redundancy with zero information loss.

## 4. Timestamps, Dates, and Cross-Platform Precision

### 4.1 Numeric Identifiers
- All integer fields MUST be serialized as JSON integer literals without fractional or exponent parts
  (e.g., `1399`, never `1399.0`, `1.399e3`, `-0`, or `"1399"`).
- `tmdbId` is bounded to `1..9007199254740991` ($2^{53} - 1$, IEEE-754 exact safe integer maximum).
  This ensures lossless representation across Android (`Long`), iOS (`Int64`), SQLite (`INTEGER`),
  JavaScript (`Number`), Python (`int`), and JSON Schema validators.

### 4.2 Timestamps (`exportedAt`, `addedAt`, `favoriteAddedAt`, `watchedAt`, `completedAt`, `ratedAt`, `updatedAt`)
- Format: strict RFC 3339 UTC `YYYY-MM-DDTHH:MM:SS[.f{1,9}]Z` with 4-digit year `0001..9999`,
  valid calendar date, `00..23` hours, `00..59` minutes, `00..59` seconds, optional 1 to 9
  fractional digits, and uppercase trailing `Z`.
- Timezone offsets (`+02:00`), lowercase `z`, leap seconds (`:60`), empty fractional dot (`.Z`),
  and `> 9` fractional digits are rejected.
- Canonical export emits `Instant.toString()` (0, 3, 6, or 9 fractional digits without trailing
  zero groups), preserving exact nanosecond precision.
- **iOS implementation note**: Swift `Foundation.Date` is backed by IEEE-754 `Double` (~microsecond
  resolution around 2026) and cannot losslessly round-trip arbitrary nanosecond instants. A future
  iOS implementation that requires nanosecond-exact round-trip SHOULD parse and persist timestamps
  as `(epochSeconds: Int64, nanos: Int32)` or canonical RFC 3339 UTC strings alongside or instead
  of `Foundation.Date`.

### 4.3 Civil Dates (`watchedDate`)
- Format: strict ISO-8601 / RFC 3339 `YYYY-MM-DD` (years `0001..9999`, valid calendar date
  including leap-year rules).
- Timezone-independent civil date: MUST NOT be shifted to the importing device's timezone.
- Import accepts every valid civil date independently of the device clock, timezone and
  `exportedAt`. Preserve original dates and instants, including fractional seconds. Manual
  entry rules and internal consistency checks remain unchanged.

## 5. Identity & Uniqueness Rules

`tmdbId` is the primary lookup and backfill ID. Aliases resolve to the same personal record.
Across the document at most 250,000 aliases are allowed. Omission and [] are equivalent.
Writers omit empty arrays. Reject null, repeated IDs and collisions with any primary or alias
within the same media type, regardless of field or record order. Movie and series IDs remain
separate. No aliases are defined for episodes.

1. **Movie namespace**: `tmdbId` MUST be unique across `movies[]` (`DUPLICATE_IDENTITY`).
2. **Series namespace**: `tmdbId` MUST be unique across `series[]` (`DUPLICATE_IDENTITY`).
3. **Cross-type reuse**: the same `tmdbId` IS ALLOWED in both `movies[]` and `series[]` because
   TMDB numbers movies and TV series independently.
4. **Episode identity**:
   - Globally across all `series[]`: an episode `tmdbId` MUST belong to at most one series
     (`CONFLICTING_REFERENCE` if reused in another series).
   - Within a single series: `(season, episode)` MUST be unique (`CONFLICTING_REFERENCE` if two
     different episode IDs claim the same coordinate), and `tmdbId` MUST be unique
     (`DUPLICATE_IDENTITY` if the same `(tmdbId, season, episode)` repeats;
     `CONFLICTING_REFERENCE` if the same `tmdbId` appears with a different `(season, episode)`).

## 6. Unknown Fields & Forward Compatibility

- Unknown properties on root, movie, series, rating, and watchedEpisode objects are **ignored** on
  import, provided they still satisfy strict JSON syntax, duplicate-key rejection, and bounded
  depth/node/string protections (`MAX_UNKNOWN_DEPTH = 16`, `MAX_UNKNOWN_NODES = 1024`,
  `MAX_OBJECT_PROPERTIES = 256`, `MAX_KEY_LENGTH = 256`, `MAX_TITLE_LENGTH = 8192`).

## 7. Symmetric Operational Limits (Export & Import)

| Limit | Value | Rationale |
|---|---|---|
| `MAX_TMDB_ID` | `9,007,199,254,740,991` ($2^{53} - 1$) | IEEE-754 exact safe integer across all platforms |
| `MAX_TITLES` (`movies + series`) | `250,000` | 5× D5 (50,000 titles); dedup set ≤ 4 MiB |
| `MAX_ALIASES` | `250,000` | Additional IDs across both collections, separate from the title count |
| `MAX_WATCHED_EPISODES` | `5,000,000` | 5× D5 100%-watched (1,000,000); dedup set ≤ 64 MiB |
| `MAX_BACKUP_BYTES` | `512 MiB` (536,870,912 B) | Comfortably covers 5× D5 uncompressed JSON (~470 MiB) |
| `MAX_TITLE_LENGTH` | `8,192` chars | Consistent with legacy title bound |
| `MAX_OBJECT_PROPERTIES` | `256` | Bounds duplicate-key tracking against key-flood DoS |
| `MAX_UNKNOWN_DEPTH` / `NODES` | `16` / `1,024` | Bounds unknown-field skipping against stack/CPU DoS |

## 8. Version Compatibility

- **Legacy v1 / v2 / v3** (`schemaVersion` in `1..3`, root `"data"` object, 50 MiB limit):
  remain readable via the preserved legacy parser without regressions.
- **v4** (`schemaVersion == 4`, root `"movies"` and `"series"` arrays): does not carry recoverable
  TMDB metadata, settings/preferences, or caches.
- **Unknown versions** (`schemaVersion < 1` or `schemaVersion > 4`): rejected with
  `UNSUPPORTED_VERSION`.

Machine-readable schema: [bingee-backup-v4.schema.json](backup/bingee-backup-v4.schema.json).
Portable conformance fixtures: [docs/backup/fixtures/v4/](backup/fixtures/v4/).
