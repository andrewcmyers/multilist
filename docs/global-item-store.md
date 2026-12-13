# A global item store for the sharing server

Status: implemented.

## The change

Today the server stores each publication as a separate graph. Every item, link, receipt,
and journal entry belongs to one graph (`source_id`), a request locks and loads one graph,
and an item can be reachable only from roots in its own graph. As a result a private
checklist that contains a shared one cannot be published, and two publications can never
come to share items.

Instead, the server keeps one global directed acyclic graph of items and links, keyed by
UUID, with no partition. A link names an item; the item's UUID is the capability to read
and edit that item and everything reachable from it. A "publication" is no longer a
server object: publishing a checklist means storing its items, and its share link is
simply the server's address and its root's UUID.

## Access

A request names an item in its URL, `/multilist/ITEM`. It may read and edit the items
reachable from that item, and no others. In addition, a request may refer to any other
item by its UUID, which it could only know by holding that capability; this is what lets
an edit attach a child that is not yet reachable from the URL's item.

- A response describes only items reachable from the URL's item. Effects of an action on
  other items (for example, a parent's completion changing) are applied but not reported.
- Item UUIDs must be unguessable: version 4 UUIDs, which the clients generate. The server
  rejects the creation of an item whose UUID it has ever stored.
- Link IDs, completion IDs, operation IDs, and cursors are not capabilities.
- Revoking access is out of scope: anyone who has seen an item's UUID keeps access to it.
- The publishing key keeps its current role: it is needed to grow storage (new items, new
  links, longer text), not to read or check off.

## Server state

- **Items**: content (name, note, due date, one-shot), version, completion IDs, and cleared
  completion IDs, keyed by item UUID.
- **Links**: link UUID to (parent, child, position). Links between any two items are
  allowed, provided they create no cycle.
- **Entry points**: the items that requests have named in their URLs, with when they were
  first used and their operation counts for rate limiting. They replace published roots
  for retirement and rate limits; they grant nothing.
- **Retirements**: one-shot items removed on completion, with the entry points that could
  see them, as today.
- **Receipts**: by operation ID alone (a UUID), with the entry point it was submitted
  through and its outcome and effects. The newest 2048 are kept.
- **Stamps**: every item, link, and retirement records the stamp of the transaction that
  last changed it (see Transactions). There is no revision and no journal.

## Requests

The paths and JSON formats stay as they are, with one extension to publishing.

- `GET /multilist/ITEM`: the snapshot of everything reachable from ITEM. 404 if the server
  has no such item. Records ITEM as an entry point.
- `PUT /multilist/ITEM` (publishing key required): store a new checklist rooted at ITEM.
  The body is a complete snapshot, as before. Records of items the server already has
  are references: the server keeps its own copies and their links, and links from new
  items attach to them. This is how a private checklist containing a shared one is
  published. Every new item must be reachable from ITEM through new items (otherwise
  409), and new link IDs must be new to the server (otherwise 409). If ITEM itself
  already exists, the request changes nothing and returns its snapshot, as before; a
  body of `{}` is still accepted, so giving a shared item its own link needs no new
  storage. Any request that names an item in its URL records it as an entry point.
- `POST /multilist/ITEM/sync`: unchanged in form. Operations may target any item
  reachable from ITEM; `addLink` may name any existing child. The reply is a full
  snapshot or a delta of what is reachable from ITEM.

## Edits

The rules of `SyncEdit` and `play` stay as they are, applied to the global graph:

- `createItem`: the parent must be reachable from ITEM; the new UUID must be new.
- `addLink`: the parent must be reachable from ITEM; the child may be any existing item;
  no cycle.
- `removeLink`, content, due dates, and check-offs: the target must be reachable from ITEM.
- Completion propagates to every parent of a changed item, including parents reachable only
  through other entry points.
- A completed one-shot item is retired only if each of its children stays reachable from
  some entry point. Retirement notices go to the entry points that could see the item.

## Cursors and deltas

A change records its stamp only on the rows it changes: changing an item touches nothing
above it. A sync finds the changes itself, since it walks everything ITEM reaches anyway to
decide what is visible.

Before a sync's transaction starts, the server reads the *watermark* W: one less than the
lowest stamp still in flight, or the highest stamp allocated if none is. Every transaction
stamped W or lower has committed, so the sync's transaction sees its changes. The reply's
cursor carries W. The next sync through ITEM sends, among what ITEM reaches now:

- the records of items stamped after the cursor's W;
- everything below links stamped after it, which may have become newly reachable;
- the retirements visible to ITEM stamped after it.

A transaction that was still in flight at the earlier sync has a stamp above that sync's W,
so the next sync picks it up; sending a record again is harmless. Cursors never expire, so
there is no full snapshot for a client that was away long.

The cursor is still a UUID: 16 bits check the store and ITEM, 48 bits hold W, and 64 bits
are a digest of the stamps of everything ITEM reaches and of its visible retirements. A
cursor from another store or another item gets a full snapshot. Clients treat an unchanged
cursor as "nothing changed", so when the digest is unchanged the server returns the
client's own cursor and an empty delta.

## Limits

- Per checklist, measured over what is reachable from the request's item: items, links,
  name and note lengths, and stored bytes, as today.
- Per server: a total number of items and links, replacing the limit of 64 publications.
- Rate: operations per minute, per entry point (it was per graph). A per-server rate
  would let one busy checklist hold up all the others.

## Transactions

Every request runs in one transaction, which starts with nothing loaded and reads rows by
key as it needs them: the items ITEM reaches, the ancestors of items whose completion or
retirement depends on other links, the entry points among those, and receipts, link IDs,
and retirements by ID. Its cache lasts only for the transaction, so the database sees
every read. Nothing locks the whole store: two writes conflict only when they touch
common rows, such as the same checklist or the rate counters of the same entry point.

- A transaction that writes is SERIALIZABLE. It first locks ITEM's entry point, which it
  updates anyway for the rate limit, so writes through one link queue instead of
  deadlocking over rows they have both read. A transaction aborted by a deadlock or
  serialization failure is retried from the start.
- A read-only transaction reads a consistent snapshot without locks, so readers never
  hold up writers. This is still serializable: writers hold their locks until they
  commit, so the order of commits is a serial order, and the snapshot holds a prefix of
  it.

In a test where four writers edit one checklist and two edit others while a reader
follows the first, MySQL detects about three deadlocks in 144 edits, each resolved by a
retry. Locking in a fixed order would avoid them, but a transaction learns what it reads
only by reading, so that would take a second pass for every write.

Stamps come from a counter that is bumped in its own small transaction, which also records
the stamp as in flight. A transaction that writes takes a new stamp on each attempt, and
its commit removes the stamp from the in-flight set together with its other changes. An
attempt that fails removes its stamp separately; stamps are never reused, and gaps are
harmless. The watermark is read without locks in one statement, so it sees the counter
and the in-flight set consistently. At startup the server clears stamps left in flight by
an earlier process. This assumes one server process per database.

Work that need not be serializable stays out of the request's transaction, so it does not
lock large ranges: the server-wide totals for the storage limits are counted beforehand,
and old receipts are pruned afterward.

## Storage

- **MySQL**: tables named with a `store_` prefix, one row per item, link, completion ID,
  entry point, retirement visibility, receipt, and in-flight stamp, with `store_state`
  holding only the stamp counter and the store's random ID. An administrator applies the
  schema; the server's own user needs only data access.
- **File store**: the same rows in one JSON document, held in memory and replaced
  atomically on each commit. Its transactions run one at a time.
- Data from per-graph servers is not converted: the store starts empty, and devices
  that followed the old checklists keep their copies as private lists, which they can
  publish again. (A conversion was written and checked against data from the previous
  server, but was dropped as not worth keeping.)

## Clients

- `Sharing.preparePublish` stops refusing shared descendants. A publication contains the
  private items and links to the shared items they contain; `acceptPublication` keeps the
  existing instances of the shared items.
- Publishing a shared item fetches it at its own link; the client no longer needs `PUT {}`.
- The current Android app works against the new server except for publishing checklists
  that contain shared ones, which it refuses on its own, as now.

## Tests

As implemented: `ConcurrentSyncTest.concurrentWritersAndReader` runs concurrent writers
on shared and separate checklists while a reader follows by deltas, and checks that no
write or change is missed (a watermark that ignores stamps in flight fails it).
`GlobalStoreTest` covers publishing around a shared checklist, deltas
and edits through either link, completion hidden from a link that does not reach the
parent, one-shot retirement with a child kept by another entry point, and refusing
unreachable new items. The existing scenario and convergence tests run unchanged against the new store, with
the file store and MySQL.

The plan was:

The existing scenario and convergence tests run unchanged against the new store, with
MySQL and with the file store. New tests cover: publishing a private checklist that
contains a shared one, then editing the shared items through either link; attaching an
item from one checklist under another with `addLink`; completion propagating to a parent
visible only through another link, without the reply revealing it; one-shot retirement
with children reachable through another entry point; and deltas across checklists that
share items.

## Not addressed

- Revoking capabilities, and per-user publishing keys.
- Garbage collection of items no entry point reaches.
- Several server processes sharing one database (in-flight stamps are cleared at startup).
- Deadlock-free retries. An attempt that loses a deadlock has learned roughly what it reads
  and writes; its retry could lock those items `FOR UPDATE` in UUID order before running,
  and start over with a larger set if the graph changed in between. Taking exclusive locks
  up front avoids shared locks being upgraded; range locks on the link index are not
  covered.
