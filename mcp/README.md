# MultiList MCP server

An [MCP](https://modelcontextprotocol.io) server that lets an AI assistant, such
as Claude Code or Claude Desktop, read and change MultiList checklists through a
MultiList sharing server. It runs on your computer under Node.js and acts as one
more device signed in to your account, using the same core as the apps.

It can reach the lists under **Shared**, which holds your account's shared
lists, and lists that it creates itself. Lists that are private on your phone
or in your browser stay out of its reach; share one to make it reachable.

## Building

```
./gradlew :mcp:dist
```

This builds the server in `mcp/build/dist`. It needs Node.js 22 or newer and has
no npm dependencies besides the core.

## Adding it to Claude Code

```
claude mcp add multilist -- node /path/to/multilist/mcp/build/dist/main.js
```

For Claude Desktop, add this to its `claude_desktop_config.json`:

```json
{
  "mcpServers": {
    "multilist": { "command": "node", "args": ["/path/to/multilist/mcp/build/dist/main.js"] }
  }
}
```

## Signing in

The server signs in with a pairing code, so it never sees your password. On a
device that is signed in, choose **Account…**, then **Sign in on another
device**, and give the assistant the code and your server's address, for
example: "Sign in to MultiList at https://lists.example.com with code
ABCD-1234."

The server keeps its lists and its session in
`~/Library/Application Support/MultiLists/mcp` on macOS, and in
`~/.local/share/multilist/mcp` elsewhere, readable only by you. Use
`--state DIRECTORY` after `main.js` to keep them somewhere else.

## Tools

| Tool            | What it does |
|-----------------|--------------|
| `show`          | Shows a list and the items under it as an outline, with IDs, completion, due dates, notes, and sharing |
| `find`          | Finds items by text in their names or notes |
| `add_items`     | Adds items, or annotations, to a list |
| `update_item`   | Renames an item or changes its note or due date; a rename reports whether it won a race |
| `set_completed` | Checks off or reopens items |
| `remove_items`  | Removes items from a list |
| `link_items`    | Puts existing items in another list as well |
| `move_items`    | Moves items from one list to another |
| `import_list`   | Creates private lists from the [MultiList file format](../docs/import-format.md) |
| `publish`       | Shares a list under its own link |
| `attach`        | Adds the shared list at a share link |
| `sign_in`       | Signs in with a pairing code |

Annotations let agents coordinate on a shared list. An annotation is an item
that holds information about its parent, such as who is working on it, and is
not checked off. Renaming is a compare-and-set: a rename succeeds only if no one
changed the name since the server last synced, so a name can serve as a lock.
For example, agents can claim an item by renaming its annotation from
`owner: none` to their own name; only one of them succeeds, and the others are
told who has it.

Every tool syncs with the server, so the assistant works with current lists and
its changes reach your other devices.

Publishing makes a list available to anyone with its link, so the server tells
the assistant to publish only when you ask it to. Claude Code asks before using
a tool until you allow it; leave `publish` to be asked each time if you like.

## Testing

`./gradlew :mcp:mcpTest`, which `./gradlew check` runs, drives the server over
standard input and output against a local debug server: it signs in with a
pairing code from another device, uses every tool, and checks that the other
devices see the changes and that the state survives a restart.
