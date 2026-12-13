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
  through and its outcome and effects, bounded as today.
- **Journal**: one global revision. Each commit records the revision it started from, the
  items it changed, the links it added, and the items it retired. It keeps the last 128
  commits, as the per-graph journal did.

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

A cursor names a revision as seen through ITEM: it is the name-based UUID of ITEM and
the revision, as before, so it needs no table and is still a UUID. A delta for ITEM since
a revision contains the records, reachable from ITEM now, of the items changed since,
plus everything below links added since (which may have become newly reachable), plus
visible retirements. If the revision is older than the journal, the reply is a full
snapshot.

## Limits

- Per checklist, measured over what is reachable from the request's item: items, links,
  name and note lengths, and stored bytes, as today.
- Per server: a total number of items and links, replacing the limit of 64 publications.
- Rate: operations per minute, per entry point (it was per graph). A per-server rate
  would let one busy checklist hold up all the others.

## Transactions

A write locks the whole store: one row in MySQL (`SELECT ... FOR UPDATE`) and the
existing monitor in the file store. Reads see one consistent snapshot. At this server's
scale this is simplest and safe. If contention appears, writes can instead lock the items
they touch, but completion propagation reaches ancestors outside the request's view, so
the set of rows to lock is not known in advance; that is a later optimization.

To begin with, a request loads every item and link. Loading only what is reachable from
the request's item and the ancestors of what it changes is a later optimization.

## Storage

- **MySQL**: the per-graph tables without `source_id`, named with a `store_` prefix:
  `graphs` became the single `store_state` row, `published_roots` became
  `store_entry_points`, and `sync_changes` became the global `store_journal`. An
  administrator applies the schema; the server's own user needs only data access.
- **File store**: one JSON document for the whole store.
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

As implemented: `GlobalStoreTest` covers publishing around a shared checklist, deltas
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
- Locking or loading less than the whole store.
