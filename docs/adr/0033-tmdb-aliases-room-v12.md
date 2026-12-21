# 0033. Preserve TMDB aliases in Room 12

Accepted on 2026-12-21 for Android backup v4.

Legacy files identify a primary reference separately from the list of references. Room 11
stored the entire list but lacked that distinction. Sorting by identifier can associate
personal history with a different primary after restore.

Store an `is_alias` flag on each external reference. Keep the existing unique key by
source, type and external ID. A lookup by any ID finds the same local work. Project one
primary per work for navigation, calendar, refresh and backfill. Restore explicit primaries
from legacy and v4 files regardless of array order. Export the remaining TMDB IDs as
[`tmdbAliases`](../backup-format-v4.md).

For pre-existing databases only, preserve the earlier numeric backfill choice. The original
primary cannot be inferred reliably after it has already been discarded. Migration keeps
every ID and leaves all personal rows intact. Importing the original legacy file restores
its explicit primary.
