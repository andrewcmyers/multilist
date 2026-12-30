# multilist

MultiList is a checklist/todo application for multiple platforms. It handles both one-time
todo items and recurring items. MultiList is designed to support multiple
reusable checklists, such as shopping lists, recipes, and trip checklists.
Importantly, these checklists are allowed to overlap. MultiList rolls together
checklist items and lists as the same sort of thing, so any checklist item can
have subitems.  However, unlike other checklist applications, it does not
impose a tree structure on items; instead, multiple items can depend on the
same item, as long as dependencies do not form a cycle. This is
handy when the same item can appear in multiple checklists.

The app can connect to a back-end server and save checklists that can then be
shared with other users by giving them the URL of the checklist. The server
also serves a fully usable web-app version of MultiList.  A publicly available
server is running at
[multilist.cs.cornell.edu](https://multilist.cs.cornell.edu), which you can
visit to get started using the web app. You may also run your own server as
described below. However, an app only connects to one server at a time.

See the file LICENSE for information about using this code.

Andrew Myers, December 2026

## Using lists

In MultiList every list is an item and every item is a (possibly
empty) list. Items are either incomplete, shown by an empty blue
checkbox, or completed, shown by a gray checked box. To mark an
item as completed, just tap on the item or its checkbox. If it has
incomplete children, the app will navigate to them instead, since a
completed item cannot have incomplete children.

Items can be either one-shot or permanent. One-shot items disappear when they
are completed; permanent ones remain but checked off. For example, one-shot
items are good for a todo list whereas permanent items are good for checklists
and grocery lists. One-shot items are created with the "+1" button; the "+∞"
button creates permanent items.  When all of the children of an item are
complete, the item itself automatically completes as well.

A third kind of item, an annotation, holds information about the item it is
under, such as who is working on it, in its name and note. Annotations are
listed under the item's note, in violet, rather than as rows; tap one to open
it. They are not checked off and do not count toward the completion of the item
they are under. AI assistants can add them through the MCP server, for example
to coordinate several agents working through a list (see
[mcp/README.md](mcp/README.md)).

Unlike in most checklist applications, an item can exist in multiple
lists. However, an item cannot be an ancestor of itself: there cannot
be any cycles. For example, if you have an item that can be bought in
multiple stores, you might add it to all of them.

Long-press a list item to edit its name or remove it from the list. Click
on the triangle or chevron on the right-hand side to navigate into a list item.

Items can be given a due date by navigating into them. A longer text note can
also be added there.  For items that are late, the checkbox is shown in red.
The next item due underneath the current item is shown, in red if late.

To see everything under a list at once, indented like an outline, choose
**Expand**, and **Collapse** to go back. Each list remembers this setting on
the device, as it does whether completed items are shown. An item that is in
more than one of the lists shown appears each time, but the items under it are
shown only the first time; later it says "shown above". Items in the outline
can be checked off, opened, selected, edited, and removed from their own lists
where they are shown.

To save space, an item in the outline whose only child is not an annotation
shares its line with that child, their names separated by a colon, and so on
down a chain of only children. The line's checkbox checks off the last item,
which completes the whole chain; its arrow and its other actions act on the first
item, the one in the list shown.

The app maintains a current selection. Items in the current selection are
highlighted in yellow. Items in the current selection can be removed or added
to the current list. The "clear" action makes the current selection empty.

To find an item in a big or deeply nested set of lists, tap the magnifying
glass and type part of its name; the dialog counts the items on the device
whose names contain what you type, ignoring case. **Go** shows the list
containing the first match, in the order the items would appear if every list
were expanded, with the match highlighted. While a match is shown, searching
again and pressing **Go** shows the next one, and after the last, the first
again. **Select** makes all the matches
the current selection, wherever they are, so that they can be added to a list,
checked off, or removed together.

## Shared lists

Anyone with a link to a shared list can read the list, check items off, and
make edits that do not make it larger. To make other changes, you need an
account on the server.

Shared lists are durable because they are replicated both on the server and the
application; they are safe as long as either the server or the app exists. It
is also possible to change servers.

### Users

Users can be created in the web app associated with the current server:
choose **Account…** and then **Create an account**, or open
`/multilist/app/#signup`, which the phone's sign-in dialog opens in the
browser. You choose a password and then enter a confirmation code, which the
server emails to you.  Signing in gives the app a session token so that you
don't have to keep entering the password. Sessions last until you sign out or leave
them unused for a year.

To sign in on another device without typing the password, choose
**Account…** on a device that is signed in, then **Sign in on another
device** (**Sign in elsewhere** on the phone). It shows a code such as
`K7Q4-MX2P`. On the other device, choose **Use a code** in the sign-in dialog
and enter it. A code works once, within ten minutes.

If you forget your password, choose **Forgot password** in the sign-in dialog
(**Forgot password?** on Android). The server emails you a code, which you enter
with a new password. Resetting your password signs you out on all your devices.
To change a password you know, choose **Account…**, then **Change password**;
your other devices stay signed in.

When you are signed in, **Shared** appears at the top of your lists.  It shows
every list you have shared from any device. A list stays where it was when you
share it, but Shared also links to it. You can add other shared lists to Shared
as well. An item can be removed from Shared but that does not delete the item
or stop sharing. Shared itself cannot be shared.

### Sharing

When viewing an item (list), choose the menu item **Share list…** to get a link for it.
If the list is not already shared, it will become a shared list.

Creating items, adding links, and adding text all require signing in as a user
with space left; the app asks you to sign in when needed, and **Account…**
shows your account. **Review shared edits…** shows rejected edits saved on the
device.

Each user has a quota, the space in bytes that the items and links they add may
use: 512 bytes for an item plus its text, and 128 for a link. Text that someone
else adds to an item counts against the item's creator. A new user gets 100 KB,
enough for about 150 items.  The server owner can increase your space quota.

A device shares with one server at a time. To switch, choose **Disconnect
from server…** on the phone, once your edits have synced. Shared lists stay on
the device as private lists, with the same item IDs. Opening a list's link again,
or sharing the list again with the same server, reunites it with the server's
copy. The server's versions of the items it has replace the device's. Items
added while disconnected are kept, including those under items that were
already shared.

## Importing and exporting lists

Checklists can be inported in .mlist format as described in
[docs/import-format.md](docs/import-format.md). Checklists can also be exported
in this format, if you want to give another user a copy of a checklist rather
than sharing the checklist itself with them.

## Building the software

### Building a signed APK for Android

Install JDK 17 or newer, Android SDK Build-Tools 37.0.0, and the Android SDK
platform listed in `project.properties`. The script builds the shared core
with Gradle, through the `./gradlew` wrapper, and includes it in the APK.
The app runs on Android 8.0 (API 26) and later. Set `ANDROID_HOME` if the SDK is outside the
default macOS location at `~/Library/Android/sdk`. Set
`ANDROID_BUILD_TOOLS_VERSION` to use another installed Build-Tools version.

```sh
./gradlew apk
```

This runs `build-apk.sh` with the version in `gradle.properties`:
`multilist.versionCode`, Android's integer version code, and
`multilist.versionName`, the displayed version name. Raise the version code
for each build you will install over an earlier one. With version 1.3.0 and
code 21, it writes `build/MultiList-1.3.0-21.apk`. `./gradlew build` builds the
app too, along with everything else, when the SDK and the signing files below
are installed; elsewhere it skips the app with a warning. The script also runs
on its own, as `./build-apk.sh` for the version in `gradle.properties` or
`./build-apk.sh 10 1.0.9` for another. This build uses the application ID
`edu.cornell.cs.multilist.shared`, so Android installs it alongside the
original MultiList app from the Play Store, with separate checklist data. Both
appear as **MultiList**. To copy checklists from the original app, export a
`.mlist` file from it and import that file into this one.

Signing reads `multilist-local.p12` (alias `multilist-local`) and `password`
from `~/.android/multilist-local-signing/`. Set `MULTILIST_SIGNING_DIR` if you
keep those two files elsewhere. Keep both files outside the repository. The
script reads them in place and Git ignores the generated `build/` directory.

### Building the iPhone app

The iPhone app is in `ios/`: a SwiftUI app over the same core as the Android
and web apps, which Gradle builds for iOS as the `MultiListCore` framework.
It needs a Mac with Xcode 27 or newer and the JDK. Open
`ios/MultiList.xcodeproj` in Xcode, choose a simulator or a connected
iPhone, and run. The project's first build phase, `ios/build-core.sh`, runs
Gradle to build the core for that configuration and platform, so the first
build takes a few minutes while Gradle downloads the Kotlin/Native compiler.
To run on an iPhone, choose your team under Signing & Capabilities; the bundle
ID is `edu.cornell.cs.multilist`, which you may need to change to one your
team can register. The app runs on iOS 17 and later, on iPhone, in portrait.
From the command line:

```sh
xcodebuild -project ios/MultiList.xcodeproj -scheme MultiList \
    -destination 'platform=iOS Simulator,name=iPhone 17' build
```

The app does what the web app does: private lists, saved in the app's
Application Support folder, plus sharing, opening shared lists, accounts and
pairing codes, syncing (also by pulling the list down), and import and export
of `.mlist` files. As in the original app, tapping an item's name
does what its check box does: it completes the item, or opens it if something
under it is incomplete. The arrow at the right opens any item, and is filled
in when something under it is incomplete. Back, or swiping from the left edge,
goes up. Swipe a row left to edit, select, or remove it, or
touch and hold it. Since an iPhone has no server of its own, the first share,
or Account…, asks for the server's address, as the Android app does. Session
tokens are kept in the keychain, for this device only. App Transport Security
lets the app reach servers only over HTTPS, except servers on the local
network, such as a test server at `http://localhost:8765`, which the simulator
reaches on the Mac.

### Running your own server

Install JDK 17 or newer. On a Mac, double-click **Start MultiList
Server.command** in Finder or run this command from the repository.

```sh
./server/run.sh
```

The launcher finds Android Platform-Tools and waits for one Android phone
over USB. Enable USB debugging and approve the prompt on the phone. The
launcher forwards the port and shows the address to enter in MultiList,
and the web page where you create an account. Leave the terminal open while
testing and press Ctrl+C to stop the server.

The first run builds the server with Gradle, which downloads its pinned
dependencies. The accounts and checklist data stay in
`~/Library/Application Support/MultiLists/sharing/` between runs.

Set `accounts.initial.quota` in the server's configuration to change user
quotas. The operator sets a user's quota with `./server/run.sh --set-quota
EMAIL BYTES`, adding the configuration file for a configured server. With file
storage, stop the server first. A server that sends no email cannot reset
forgotten passwords, so its operator sets a new one with
`./server/run.sh --reset-password EMAIL`, which asks for the password and signs
the user out on all their devices; again add the configuration file for a
configured server, and stop a server with file storage first. Items completed and removed as one-shots stop
counting; items unlinked from a list stay on the server and still count.

For local Mac or USB debugging, double-click **Start MultiList Debug
Server.command** or run `./server/run.sh --local-debug`. The server then
also lets requests without a signed-in user add to lists, although the apps
still ask you to sign in. It uses the same data. Add `--local-debug` before a
configuration file, as in `./server/run.sh --local-debug server.properties`,
to debug with that file's storage, such as MySQL. Never use debug mode on a
server that others can reach.
A normal server accepts lists of up to 10,000 items, 60,000 links, and 8 MiB,
counting everything a list contains, and up to 1,000,000 items in all. Debug
mode doubles these limits. If a limit is exceeded, the server window shows which
one. Use the normal launcher for access through an HTTPS reverse proxy.

Run `./server/run.sh --in-memory` to start a local server with an empty
checklist store, and no accounts, whose memory is discarded when the server
exits.

To email codes, set `mail.smtp.host` and `mail.from` in the server's
configuration, and the other `mail.` settings your SMTP server needs; see
[the example configuration](server/server.properties.example). A password for
the SMTP server goes in an owner-only file named by `mail.smtp.password.file`.
Check the settings with `./server/run.sh CONFIG_FILE --test-email ADDRESS`,
which sends a test message and exits.

For an Android emulator on the same Mac, use `http://10.0.2.2:8765`. A
trusted HTTPS reverse proxy can provide access over Wi-Fi. Keep share
URLs private, since anyone who has one can read the checklist and check
off its tasks. A share link names an item by its ID, and that ID gives access
to the item and everything it contains, including checklists inside it that
were shared separately.

Open `/multilist/` in a browser to check that requests reach the sharing
server. It replies with “MultiList sharing server is running.”

On the first device, open a list and pick **Share
list…**. Enter the server address, and sign in when asked. On the second
device, open the private list where the shared list should appear,
pick **Open shared list…**, and paste the copied link. The private
attachment stays on the device.

### Running tests

Run `./server/test.sh` to exercise the concurrent sync
scenarios with two client models against a temporary local server.
Use `./server/test.sh --histories 100` to sample 100 histories per topology.
The suite tests clients using the same published root and clients using
different roots of an overlapping DAG. It defaults to 24 histories each.
By default, randomized histories use the real HTTP server with in-memory
storage, and the fixed scenarios use a temporary state file for restart and
recovery. The script runs `./gradlew :tests:check`, which also runs the
model, file-format, and wire-format tests. The core's own tests run on the JVM
and in Node.js, so running them needs Node.js 22 or newer with npm on the
`PATH`; npm installs the JavaScript test tools that
`kotlin-js-store/package-lock.json` pins. Their `test/fixtures` hold state
recorded by the original Java model; `FixtureTest` checks that it still reads
back identically, and `StorageTest` checks that the saved state converts to
`state.json` and reads back the same.

## Sharing protocol

A list that contains shared lists can be shared too. The server
keeps one copy of the shared items, which then sync through either link. The
server stores every item once, by its ID, in one graph; a link is simply a way
in. Sync the shared lists first: sharing waits until their pending
edits have reached the server.

Removing the last local attachment stops sync and discards pending edits
after confirmation when children or edits would be lost. A server response
that the checklist is unavailable also stops sync and keeps the cached
checklist as a local copy.

The HTTP API has JSON Schemas for the
[publish request](server/publish.schema.json),
[sync request](server/sync-request.schema.json),
[sync response](server/sync-response.schema.json), and
[checklist snapshot](server/snapshot.schema.json).

Shared edits are saved locally and sent when the app can reach the server.
Automatic sync runs in the foreground for shared items at or below the
current view, at least five seconds apart. It backs off during inactivity
up to a five-minute interval.
Choose **Sync shared lists** to sync all subscriptions immediately.
Each check-off has its own ID.
Reopening clears the completion IDs the device observed, so an unseen
check-off survives. The server applies the action to its current graph,
updates parent completion, and retires completed one-shots whose children
stay reachable. A blocked removal leaves the one-shot complete and attached.
Parent links stay in place on an offline device until confirmation. Retrying
the same action cannot repeat its cleanup. The server keeps cleared
completion IDs so that retries remain safe after receipt compaction.

### Web app

The sharing server also serves a web version of MultiList at `/multilist/app/`,
for example `http://127.0.0.1:8765/multilist/app/` with the local server. It does what the
Android app does, with the same core: private checklists, which stay in the
browser's storage, plus sharing, opening shared lists, and syncing.
Opening a share link in a browser leads to the web app, which offers to add
that checklist. Everything the server offers is under `/multilist/`, so an
HTTPS reverse proxy needs to forward only that path, as in this Apache
configuration:

```apache
ProxyPass        /multilist/ http://127.0.0.1:8765/multilist/
ProxyPassReverse /multilist/ http://127.0.0.1:8765/multilist/
```

The web app's menu offers the Android app for download when the server's
configuration names an APK file with `android.apk.file`. Build it with
`./gradlew apk` and copy the file from `build/` to that path on the server,
for example with `scp build/MultiList-1.3.0-21.apk server:multilist-server/MultiList.apk`.
The server reads the file on each download, so a new copy is offered at once.
Android asks before installing an app from a browser. The local server
started by `run.sh` offers the newest APK in `build/`.

The page talks only to the server it came from: it can publish there and open
that server's share links, but not reach other servers. It keeps its session
token in the browser's local storage, where any script running on the page could
read it; the server sends a Content Security Policy that lets the page run
only its own scripts. Use a private browser profile on a shared computer, and
sign out when you are done.

### MySQL storage

Create a database and apply the [InnoDB schema](server/mysql-schema.sql) as a
database administrator.

```sh
mysql --user=admin --password multilist < server/mysql-schema.sql
```

Give the server's database user `SELECT`, `INSERT`, `UPDATE`, and `DELETE`
access to that database. Then describe the server in a properties file,
starting from [server.properties.example](server/server.properties.example).
The file holds no secrets. The database password goes in its own file,
readable only by its owner, which the configuration names. The server refuses
to start if group or others can read it.

```sh
mkdir -p ~/multilist-server && cd ~/multilist-server
cp /path/to/multilist/server/server.properties.example server.properties
(umask 077; stty -echo; head -n 1 > mysql-password; stty echo)  # type the database password, then Return
# Edit server.properties: mysql.url, mysql.user, and mysql.jar.
/path/to/multilist/server/run.sh server.properties
```

Relative paths in the file are resolved against its own directory.
`mysql.jar` names the MySQL Connector/J JAR, which the server loads itself.
A new database starts empty.

To verify a database setup, write a configuration whose `mysql.*` settings
name a dedicated empty test database with the schema applied, and run
`./server/test.sh --mysql CONFIG_FILE`. This runs the fixed HTTP, restart,
and randomized convergence scenarios through MySQL. The runner empties the
database after each batch, so give it a database of its own.

## Project layout

The project builds with Gradle (`./gradlew`) and needs JDK 17 or newer. The
JavaScript build, the web app, and their tests also need Node.js 22 or newer
with npm.

 `core`       | The checklist model, the sharing rules, and the JSON formats, shared by the server and the apps
 `server`     | The sharing server
 `client-jvm` | The Android app's file import and export and its HTTP client, built for the tests
 `web`        | The web app, which the server serves at `/multilist/app/`
 `mcp`        | The MCP server, through which an AI assistant reads and changes checklists; see [mcp/README.md](mcp/README.md)
 `ios`        | The iPhone app, an Xcode project, built with Xcode rather than Gradle
 `tests`      | Model, file-format, wire-format, and client-server tests, run by `./gradlew :tests:check`

The Android app itself is in `src` and `res` and is built by `build-apk.sh`.

The core is Kotlin Multiplatform. Most of it is in `core/src/commonMain`, which
builds for the JVM, for JavaScript, and, on macOS, for iOS. Its tests are in
`core/src/commonTest`, which run on each of these; on macOS the iOS tests run
in the iOS Simulator, which Xcode installs with
`xcodebuild -downloadPlatform iOS`. Besides the model, it holds what the apps share above the
model: `app.Workspace`, the user's operations, which apply locally or are queued
for the server; `sharing.SharingProtocol`, the requests to the server and the
meaning of its responses; and `sharing.SyncRun`, one round of syncing. The
platforms only send the requests. `jvmMain` adds reading of the Java-serialized
data that earlier Android versions saved, and `Wire` and `Storage`, which give
Java code the JSON formats as org.json values. `jsMain` and `iosMain` hold the few platform
functions for JavaScript and iOS. `client.MultiListApp`, in `commonMain`, is
the API that the web app and the iPhone app use: it names items by ID and
returns plain values to draw, and leaves sending HTTP requests and keeping
state to the app. Its functions that can throw declare it with `@Throws`,
since in Swift an undeclared Kotlin exception ends the app.

`./gradlew :core:assembleMultiListCoreXCFramework` builds the core for iOS as
`core/build/XCFrameworks/release/MultiListCore.xcframework`; the Xcode
project instead builds just the framework it needs, through
`:core:embedAndSignAppleFrameworkForXcode`. Other hosts, such as a Linux
server, skip the iOS targets.

`./gradlew :core:jsNodeProductionLibraryDistribution` builds that API as an ES
module with TypeScript definitions in `core/build/dist/js/productionLibrary`.
`core/src/jsLibraryTest` uses the module from JavaScript, and runs as part of
`./gradlew :core:check`.

The web app code is in `web/src`. UI code is in `app.ts`.  `./gradlew
:web:site` type-checks and compiles it and assembles it with the core library
in `web/build/site`. For testing, `web/test/check-page.mjs` drives the page
in headless Chrome against a local server, with two browsers sharing a
checklist. It runs with `./gradlew :tests:check` when Chrome or Chromium is
installed (set `CHROME` to its path if it is elsewhere).
