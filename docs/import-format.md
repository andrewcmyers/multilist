# The MultiList file format

MultiList exports and imports checklists as JSON files, usually named with the
extension `.mlist`. This document describes that format, so that people and
programs, including AI agents, can convert checklists from other apps, notes,
or email messages into files that MultiList can import.

The format is the same regardless of which version of the app is being used:
Android, iPhone, or the web app.

## Importing a file

Open the list that should receive the imported checklist, choose **Import…**
from the menu, and pick the file. The imported checklist becomes a new item in
the currently open list, with its own items under it. A [backup](#several-lists-at-once-a-backup)
can instead be added to the open list or replace all lists.

A file can only be imported into a private list. To share
imported lists, import them first and then share them.

Importing makes a fresh copy: every item gets a new ID (UUID), so importing the same
file twice gives two independent copies with nothing shared.

The imported file should have the extension `.mlist` or `.json`, since
some apps' file pickers offer only files with one of those extensions.

## Example

A checklist named Groceries, holding Milk and Bread. Fields that have their
usual values can be left out, as here; [A fuller example](#a-fuller-example)
shows them all.

```json
{
  "format": "multilist",
  "version": 1,
  "kind": "checklist",
  "root": "d595cd0a-af06-49df-9ccb-2909d083331a",
  "items": [
    {
      "id": "d595cd0a-af06-49df-9ccb-2909d083331a",
      "name": "Groceries",
      "children": [
        { "itemId": "d634677d-9258-4570-8ba2-2a190298f39d", "id": "37b2ce46-97f0-40ea-ad04-399a9f40f359" },
        { "itemId": "cf12131f-6c37-4ec8-8d36-bc6344699d36", "id": "95aa14b3-bc12-45b1-bc66-de70c589c912" }
      ]
    },
    { "id": "d634677d-9258-4570-8ba2-2a190298f39d", "name": "Milk" },
    { "id": "cf12131f-6c37-4ec8-8d36-bc6344699d36", "name": "Bread" }
  ]
}
```

## How an import file is organized

In MultiList, each checklist is an item, and its entries are its child items, which
can have children of their own, to any depth. An item can be in more than one
list at once: it is then the same item in each, so checking it off in one
checks it off in all.

An import file therefore lists each item once in one flat array. Items
name their children by ID. The root item (the checklist being exported) is
identified at the top

### The input format

| Field     | Type   | Meaning |
|-----------|--------|---------|
| `format`  | string | Always `"multilist"`. |
| `version` | number | The format version: `1`. |
| `kind`    | string | `"checklist"` for one checklist, or `"model"` for a [backup](#several-lists-at-once-a-backup). |
| `root`    | ID     | The ID of the root item, which must be in `items`. |
| `items`   | array  | Each item in the document, as described below. |

### An item

Only `id` and `name` are required. The other fields can omitted and
receive a default value.

| Field           | Type            | Default    | Meaning
|-----------------|-----------------|------------|---------
| `id`            | ID              | (required) | The item's unique ID
| `name`          | string          | (required) | The text shown for the item. May be empty.
| `note`          | string          | `""`       | A longer note, shown when the item is open. Line breaks are kept.
| `due`           | number or null  | `null`     | The due date and time, in milliseconds since 1970-01-01T00:00:00Z, or `null` for none. See [Due dates](#due-dates).
| `oneShot`       | boolean         | `false`    | Whether the item is removed from its lists once it is completed, like an errand, vs. permanent, like an item on a packing list that is reused later.
| `completed`     | boolean         | see below  | Whether the item is checked off.
| `showCompleted` | boolean         | `true`     | Whether the item, when open, shows its completed children.
| `sort`          | string          | none       | How the item, when open, sorts its children: `"name"` or `"date"` (by due date). Without it, they are shown in the order of `children`.
| `children`      | array of links  | `[]`       | The item's children, in the order to show them.

### A link

Each entry in `children` is an object:

| Field    | Type | Meaning |
|----------|------|---------|
| `itemId` | ID   | The ID of the child item, which must be in `items`. |
| `id`     | ID   | An ID for this link itself, unique among all links in the document. |

### IDs

Every ID is a UUID written in canonical form: 32 lowercase hexadecimal digits
in groups of 8, 4, 4, 4, and 12, separated by hyphens, such as
`d595cd0a-af06-49df-9ccb-2909d083331a`. Uppercase letters and braces are not
accepted. Any UUID generator works, for example `uuidgen | tr A-Z a-z`, or
`uuid.uuid4()` in Python. Since importing assigns new IDs, the IDs only need
to be unique within the file.

### Rules for the whole document

- Every `itemId` in a link names an item in `items`.
- No two items have the same `id`, and no two links have the same `id`.
- The root has no parent: no link names it.
- There are no cycles: an item is never its own descendant.
- Every item can be reached from the root through links. (Items that cannot
  be reached are dropped on import.)

A file that breaks one of these rules is refused with an error message.

## Completion

`completed` should agree with the items' children, as MultiList keeps it:

- An item with no children is completed if it is checked off.
- An item with children is completed exactly when all of its children are.

The simplest way to follow these rules is to give `completed` only for items
with no children that are checked off, and leave it out everywhere else. An
item without `completed` is open if it has no children, and otherwise is
completed exactly when all of its children are.

MultiList does not correct values that are given, so a parent marked
completed with an open child would show as checked off.

A completed item with `oneShot` set would normally have been removed already,
so one-shot items should either be marked not completed, or omitted.

## Due dates

`due` is a moment in time, not just a day.  To give an item a due day, use a
time near the end of that day in the user's time zone, so that it shows as late
only after the day is over. For example, 11:59 p.m. on January 8, 2027 in New
York (UTC−5) is `1799470740000`. In Python:

```text
from datetime import datetime
from zoneinfo import ZoneInfo
int(datetime(2027, 1, 8, 23, 59, tzinfo=ZoneInfo("America/New_York")).timestamp() * 1000)
```

When a source has no due date, leave out `due`, or give it as `null`.

## A fuller example

A trip checklist with a note and a due date. Its Packing list is sorted by name,
Buy snacks is a one-shot errand, Book hotel is already done, and Charger is in
two lists, Packing and Before leaving, so checking it off in one checks it off
in both.

```json
{
  "format": "multilist",
  "version": 1,
  "kind": "checklist",
  "root": "79d745a6-3caa-4102-9795-55649cbcf18b",
  "items": [
    {
      "id": "79d745a6-3caa-4102-9795-55649cbcf18b",
      "name": "Trip to Ithaca",
      "note": "Leave by 8 a.m.\nTake the scenic route.",
      "due": 1799470740000,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": [
        { "itemId": "7348a8c6-5ecf-4ecd-9e6c-a0f9bee21548", "id": "ea375446-d655-485c-8864-089d875b759b" },
        { "itemId": "3b86039d-1276-4b5c-9e63-856fbb97bfc5", "id": "e157ab58-e901-4138-976d-8066fa760fc2" },
        { "itemId": "2c391fd5-33d9-4e31-8372-f6f917b6aac3", "id": "47ae50f8-0dac-42a6-becf-6b256aa29575" },
        { "itemId": "9b57b487-8171-43f1-b439-1f429b2d0960", "id": "c1d01cbf-d13e-48a7-bf80-fc74cd1d110e" }
      ]
    },
    {
      "id": "7348a8c6-5ecf-4ecd-9e6c-a0f9bee21548",
      "name": "Packing",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "sort": "name",
      "children": [
        { "itemId": "1244ceeb-abd5-4185-b99f-e75d8761c972", "id": "948756e3-0cfd-4a20-83ad-787d2d95f96d" },
        { "itemId": "b97e678d-7c74-40cb-98f5-b5a332d35afd", "id": "08b3fc4e-6cfd-4980-babc-342d4f74c6b3" }
      ]
    },
    {
      "id": "3b86039d-1276-4b5c-9e63-856fbb97bfc5",
      "name": "Book hotel",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": true,
      "showCompleted": true,
      "children": []
    },
    {
      "id": "2c391fd5-33d9-4e31-8372-f6f917b6aac3",
      "name": "Before leaving",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": [
        { "itemId": "b97e678d-7c74-40cb-98f5-b5a332d35afd", "id": "5660fcf8-972b-4d29-902f-f0f7939f6d1b" },
        { "itemId": "563af24f-7281-4e93-98cd-b54bab004da6", "id": "8b1c78fd-cf43-47a3-b525-060d9fa288ea" }
      ]
    },
    {
      "id": "9b57b487-8171-43f1-b439-1f429b2d0960",
      "name": "Buy snacks",
      "note": "",
      "due": null,
      "oneShot": true,
      "completed": false,
      "showCompleted": true,
      "children": []
    },
    {
      "id": "1244ceeb-abd5-4185-b99f-e75d8761c972",
      "name": "Toothbrush",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": []
    },
    {
      "id": "b97e678d-7c74-40cb-98f5-b5a332d35afd",
      "name": "Charger",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": []
    },
    {
      "id": "563af24f-7281-4e93-98cd-b54bab004da6",
      "name": "Water the plants",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": []
    }
  ]
}
```

## Several lists at once: a backup

A document whose `kind` is `"model"` holds several checklists. Its root stands
for the top level of all lists: it is not shown, and its children are the
checklists. Exporting from the top level of the app writes this kind of file. On
import, the app offers to add its checklists to the open list, or to replace all
lists with them. Give the root the name `"ALL"`, and leave out its `completed`
or set it to false.

```json
{
  "format": "multilist",
  "version": 1,
  "kind": "model",
  "root": "0c49dd20-0a4a-4b03-a2a9-769524327a69",
  "items": [
    {
      "id": "0c49dd20-0a4a-4b03-a2a9-769524327a69",
      "name": "ALL",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": [
        { "itemId": "c9fd648a-18c3-4083-838a-6cc883897933", "id": "a84458ce-6105-4958-87c8-ea22e79fa8aa" },
        { "itemId": "acabbd0a-6ec3-417f-a8bd-99e115750f9a", "id": "9fa4b4ea-21a2-4ab6-8d77-5fb20d8ba665" }
      ]
    },
    {
      "id": "c9fd648a-18c3-4083-838a-6cc883897933",
      "name": "Groceries",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": [
        { "itemId": "096eba21-fe66-41e0-8fc7-ef90c91e7eff", "id": "737e0a5d-fdb7-4e5e-8fff-7020c731c904" }
      ]
    },
    {
      "id": "096eba21-fe66-41e0-8fc7-ef90c91e7eff",
      "name": "Eggs",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": []
    },
    {
      "id": "acabbd0a-6ec3-417f-a8bd-99e115750f9a",
      "name": "Chores",
      "note": "",
      "due": null,
      "oneShot": false,
      "completed": false,
      "showCompleted": true,
      "children": []
    }
  ]
}
```

A backup written by the app may also have a `sharing` field, with the device's
sharing state. Importing ignores it; a converter should leave it out.

## Converting from other sources

These steps work for checklists from other apps, notes, documents, and email
messages, whether a person or an agent follows them.

1. **Find the items and their nesting.** Typical sources:
   - Markdown task lists: `- [ ] Milk` is an open item and `- [x] Bread` a
     checked-off one.
   - Bulleted or numbered lists, in plain text, HTML, or an email message.
     Indentation or nested lists give the children.
   - Headings followed by lists: each heading becomes an item whose children
     are the entries under it.
   - Lines of plain text, one item per line.
   - Other apps' exports, such as CSV or JSON, which usually have a column or
     field for the text, the completion, the due date, and the parent.
2. **Choose the root.** For one list, its title, such as the subject of an
   email, becomes the root item's name, and its entries become the root's
   children. For several unrelated lists, write a `"model"` document whose
   root's children are the lists.
3. **Fill in the fields.** Put each item's text in `name`, and any longer
   description, link, or quantity that does not fit on one line in `note`. Strip
   list markers such as `- `, `* `, `1. `, and `[ ]` from names. Set
   `completed: true` on checked-off items with no children, as in
   [Completion](#completion), convert due dates as in [Due dates](#due-dates),
   and use `oneShot: true` for errands that should disappear once done. Leave
   out fields that have their default values.
4. **Reuse items that appear in several lists.** If the same task belongs in two
   lists, as when an email has a Today list and a By project list, give it one
   item and link to it from each list, rather than writing two items.
5. **Assign IDs.** Generate a new UUID for every item and every link.
6. **Check the rules** in [Rules for the whole document](#rules-for-the-whole-document),
   then save the file with the extension `.mlist` and import it.

For an email such as:

```text
Subject: Before the party

- [x] Send invitations
- [ ] Buy food
  - [ ] Chips
  - [ ] Salsa
- [ ] Clean the living room
```

the root is named Before the party and has three children. Send invitations is
completed; Buy food has two children, Chips and Salsa, and is not completed,
since they are open; Clean the living room is open, so the root is not
completed either.

## Limits

The apps accept large files, but a list must fit the sharing server's limits to
be shared: at most 10,000 items, names of up to 500 characters, and notes of up
to 10,000 characters, on the standard server.
