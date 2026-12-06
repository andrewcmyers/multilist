# multilist
Multilist is a checklist/todo application for Android. It handles both one-time
todo items and recurring checklists. Multilist is designed to support multiple
reusable checklists, such as shopping lists, recipes, and trip checklists.
Importantly, these checklists are allowed to overlap. Multilist rolls together
checklist items and lists as the same sort of thing, so any checklist item can
have subitems.  However, unlike other checklist applications, it does not
impose a tree structure on items; instead, multiple items can depend on the
same item, as long as dependencies do not form a cycle. This is
handy when the same item can appear in multiple checklists.

Available on the Google Play Store at https://play.google.com/store/apps/details?id=edu.cornell.cs.multilist

A longer term goal is to make it use Fabric
(http://www.cs.cornell.edu/projects/Fabric) as the back end for persistent
storage. Using Fabric will allow checklists to be shared securely among
multiple users.

See the file LICENSE for information about using this code.

Andrew Myers, April 2017

## Build a signed APK

Install a JDK, Android SDK Build-Tools 37.0.0, and the Android SDK platform
listed in `project.properties`. Set `ANDROID_HOME` if the SDK is outside the
default macOS location at `~/Library/Android/sdk`. Set
`ANDROID_BUILD_TOOLS_VERSION` to use another installed Build-Tools version.

```sh
./build-apk.sh 10 1.0.9
```

The arguments are Android's integer version code and the displayed version
name. Use a higher version code when updating an installed MultiLists build.
The example writes `build/MultiLists-1.0.9-10.apk`. This build appears as
**MultiLists** and uses the application ID `edu.cornell.cs.multilist.shared`.
Android installs it alongside the existing MultiList app with separate
checklist data. To copy checklists between them, export a `.mlist` file from
MultiList and import it into MultiLists.

Signing reads `multilist-local.p12` (alias `multilist-local`) and `password`
from `~/.android/multilist-local-signing/`. Set `MULTILIST_SIGNING_DIR` if you
keep those two files elsewhere. Keep both files outside the repository. The
script reads them in place and Git ignores the generated `build/` directory.

## Try the single-server sharing prototype

Install JDK 17 or newer. On a Mac, double-click **Start MultiLists
Server.command** in Finder or run this command from the repository.

```sh
./server/run.sh
```

The launcher finds Android Platform-Tools and waits for one Android phone
over USB. Enable USB debugging and approve the prompt on the phone. The
launcher forwards the port and shows the address and publishing key to
enter in MultiLists. Leave the terminal open while testing and press Ctrl+C
to stop the server.

The first run downloads the pinned JSON-java dependency and creates a random
publishing key. The key and checklist data stay in
`~/Library/Application Support/MultiLists/sharing/` between runs. To retrieve
the key from a separate command, use `./server/run.sh --print-publishing-key`.

For local Mac or USB debugging, double-click **Start MultiLists Debug
Server.command** or run `./server/run.sh --local-debug`. It displays a
two-digit hex publishing key for that session and uses the same checklist
data. Debug mode accepts up to 2,000 items, 12,000 links, and a 2 MiB
publication request. If a limit is exceeded, the server window shows which
one. Use the normal launcher for access through an HTTPS reverse proxy.

For an Android emulator on the same Mac, use `http://10.0.2.2:8765`. A
trusted HTTPS reverse proxy can provide access over Wi-Fi. Keep share
URLs private, since anyone who has one can read the checklist and check
off its tasks.

On the first device, open a checklist and pick **Publish
checklist…**. Enter the server address and publishing key. On the second
device, open the private checklist where the shared checklist should appear,
pick **Open shared checklist…**, and paste the copied link. The private
attachment stays on the device.

The HTTP API has JSON Schemas for the
[publish request](server/publish.schema.json),
[sync request](server/sync-request.schema.json),
[sync response](server/sync-response.schema.json), and
[checklist snapshot](server/snapshot.schema.json).

Check-offs are saved locally and sent when the app can reach the server.
The app refreshes when it resumes, when you enter a shared checklist after
a cooldown, or when you select **Sync shared checklists**. It retries in
the foreground while edits are pending. Parents update from their children.
The app requests removal
when a one-shot completes. The server removes its links and records a
tombstone in one commit, provided every child stays reachable. When a child
needs the one-shot's path, the app can check it off and keep the attachment.
For an offline check-off, parent links stay in place until confirmation.
Update the server and both apps together for one-shot sharing.

Copy the share link from the published root to share exactly that checklist.
Removing the last local attachment stops sync and discards pending edits
after confirmation when children or edits would be lost. A server response
that the checklist is unavailable also stops sync and keeps the cached
checklist as a local copy.

A checklist URL authorizes removal of its reachable one-shot items. For
operator API calls that remove reusable items, configure a separate random
`MULTILIST_DELETE_TOKEN` and send it as the authorization bearer token.

The prototype uses one server. Shared names, notes, due dates, and manual
child-link edits are still read-only.
