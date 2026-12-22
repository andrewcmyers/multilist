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
also serves a fully usable web-app version of MultiList. You can run your own
server, but there is a publicly available server running at
[multilist.cs.cornell.edu](https://multilist.cs.cornell.edu), which you can
visit to get started using the web app version.  However, the app only connects
to one server at a time.

See the file LICENSE for information about using this code.

Andrew Myers, December 2026

## Build a signed APK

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

This version saves its checklists, and exports `.mlist` files, as JSON in the
format that `core/.../model/Storage.kt` describes. It still imports `.mlist`
files from the original MultiList app, which used Java serialization, and the
first launch after an upgrade from it converts the saved checklists. Versions
of this app from before December 13, 2026, also used Java serialization, with
item IDs as text. Their `.mlist` files still import, as new private lists, but
their saved state, which includes sharing, is no longer read: a phone that
upgrades from one keeps it aside and starts empty. The original MultiList
app cannot import the JSON files.

Signing reads `multilist-local.p12` (alias `multilist-local`) and `password`
from `~/.android/multilist-local-signing/`. Set `MULTILIST_SIGNING_DIR` if you
keep those two files elsewhere. Keep both files outside the repository. The
script reads them in place and Git ignores the generated `build/` directory.

## Build the iPhone app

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

The app icon, `ios/MultiList/Assets.xcassets/AppIcon.appiconset/icon-1024.png`,
redraws the Android launcher icon at 1024 pixels, without transparency, as the
App Store requires.

## Try the single-server sharing prototype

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

A list that contains shared lists can be shared too. The server
keeps one copy of the shared items, which then sync through either link. The
server stores every item once, by its ID, in one graph; a link is simply a way
in. Sync the shared lists first: sharing waits until their pending
edits have reached the server.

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
the same action cannot repeat its cleanup. The prototype keeps cleared
completion IDs so that retries remain safe after receipt compaction.
Update the server and both apps together to use the new actions.

Choose **Share list…** on an already-shared child to give it a link
of its own. Its URL uses its existing UUID and exposes the child and its
descendants. Edits sync through both URLs, and the child's own URL still
works after its link under the parent is removed.
Removing the last local attachment stops sync and discards pending edits
after confirmation when children or edits would be lost. A server response
that the checklist is unavailable also stops sync and keeps the cached
checklist as a local copy.

Use **+1** or **+∞** inside a shared list to add an item. Long-press a
row to edit its name or remove its attachment. Select an item and paste it
elsewhere in the same shared list to add another attachment. Open the
item to edit its note or due date. Creating items, adding links, and growing
text require a signed-in user with space left; the app asks you to sign in
when needed, and **Account…** shows your account. **Review shared edits…**
shows rejected edits saved on the device.

### Users

Anyone with a share link can read the list, check items off, and make edits
that do not make it larger. Sharing a list and adding to one need an account
on the server. Create one in the web app: choose **Account…** and then
**Create an account**, or open `/multilist/app/#signup`, which the phone's
sign-in dialog opens in the browser. You choose a password and then enter a
confirmation code, which the server emails to you. It sends a code to an
address at most once a minute, and at most 100 codes an hour in all. A server
with no SMTP server configured shows the code on the page instead, which means
it does not confirm that you own the address.
Signing in gives the app a session token, which it keeps instead of the
password. A session lasts until you sign out or leave it unused for a year.

To sign in on another device without typing the password, choose
**Account…** on a device that is signed in, then **Sign in on another
device** (**Sign in elsewhere** on the phone). It shows a code such as
`K7Q4-MX2P`. On the other device, choose **Use a code** in the sign-in dialog
and enter it. A code works once, within ten minutes. The phone's sign-in
fields also work with password managers.

When you sign in, **Shared** appears at the top of your lists, with a folder
in place of a check box. It shows every list you have shared from any device
you were signed in on, so a new device has them all as soon as it syncs. A
list stays where it was when you share it; Shared also links to it. Lists that
others shared with you, and items in shared lists, appear there only if you
add them: select them, open Shared, and choose Add here. Shared holds only
shared items, from its own server. Removing an item from Shared removes it
there on all your devices, and the item itself stays shared. Shared cannot be
shared.
Signing out removes Shared from the device, unless some lists are only there;
then it stays as an ordinary list. Each server has its own Shared, and a
device signed in before Shared existed adds the lists it follows that you
created, once.

To email codes, set `mail.smtp.host` and `mail.from` in the server's
configuration, and the other `mail.` settings your SMTP server needs; see
[the example configuration](server/server.properties.example). A password for
the SMTP server goes in an owner-only file named by `mail.smtp.password.file`.
Check the settings with `./server/run.sh CONFIG_FILE --test-email ADDRESS`,
which sends a test message and exits.

Each user has a quota, the space in bytes that the items and links they add
may use: 512 bytes for an item plus its text, and 128 for a link. Text that
someone else adds to an item counts against the item's creator. A new user
gets 100 KB, about 150 items; set `accounts.initial.quota` in the server's
configuration to change that. The operator sets a user's quota with
`./server/run.sh --set-quota EMAIL BYTES`, adding the configuration file
for a configured server. With file storage, stop the server first. Items
completed and removed as one-shots stop counting; items unlinked from a list
stay on the server and still count. Items shared before users existed count
against no one.

When the server rejects an edit, its sync reply says why: the user must sign
in, their space is used up, the list or a name or note is too large, the server
is full, or a one-shot item cannot be reopened. The apps say so, and offer to
sign in when that is the reason and you asked for the sync.

A device shares with one server at a time. To switch, choose **Disconnect
from server…** on the phone, once your edits have synced. The lists stay on
the device as private lists, with their item IDs. Opening a list's link again,
or sharing the list again with the same server, reunites it with the server's
copy. The server's versions of the items it has replace the device's. Items
added while disconnected are kept, including those under items that were
already shared. The web app always uses the server that serves it, so it has
no such command. Run `./server/test.sh` to exercise the concurrent sync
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

Run `./server/run.sh --in-memory` to start a local server with an empty
checklist store, and no accounts, that is discarded when the server exits.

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
A new database starts empty. Existing publications
in `state.json` remain accessible with `storage=file`.

A database made before users needs two more columns. With the server stopped,
apply [the users migration](server/mysql-users-migration.sql) once and then
the schema again, which adds the account tables:

```sh
mysql --user=admin --password multilist < server/mysql-users-migration.sql
mysql --user=admin --password multilist < server/mysql-schema.sql
```

Servers before Shared had no `account_shared_lists` table. The server refuses
to start without it, so apply the schema again, which adds it and changes
nothing else:

```sh
mysql --user=admin --password multilist < server/mysql-schema.sql
```

The schema keeps each ID (a UUID) as its 16 bytes in a `BINARY(16)` column.
A database that keeps them as text, in `CHAR(36)` columns, as servers before
binary IDs did, needs [the binary ID migration](server/mysql-binary-ids-migration.sql),
applied once after the steps above; the server refuses to start until it is.
Stop the server and back up the database first:

```sh
mysqldump --user=admin --password multilist > multilist-backup.sql
mysql --user=admin --password multilist < server/mysql-binary-ids-migration.sql
```

Servers before users used a sharing key. They no longer read
`publishing.key.file`, and its file can be deleted. A `state.json` from before
users reads as it is.

Servers before December 2026 stored each publication as a separate graph,
and their data is not converted. Start such a server over with an empty
database, with the schema applied, or with no `state.json`; the server refuses
to open a `state.json` in the old format. Devices that followed its checklists
keep their copies as private lists and can publish them again.

To verify a database setup, write a configuration whose `mysql.*` settings
name a dedicated empty test database with the schema applied, and run
`./server/test.sh --mysql CONFIG_FILE`. This runs the fixed HTTP, restart,
and randomized convergence scenarios through MySQL. The runner empties the
database after each batch, so give it a database of its own.

## Project layout

The project builds with Gradle (`./gradlew`) and needs JDK 17 or newer. The
JavaScript build, the web app, and their tests also need Node.js 22 or newer
with npm.

| Module | Contents |
|---|---|
| `core` | The checklist model, the sharing rules, and the JSON formats, shared by the server and the apps |
| `server` | The sharing server |
| `client-jvm` | The Android app's file import and export and its HTTP client, built for the tests |
| `web` | The web app, which the server serves at `/multilist/app/` |
| `ios` | The iPhone app, an Xcode project, built with Xcode rather than Gradle |
| `tests` | Model, file-format, wire-format, and client-server tests, run by `./gradlew :tests:check` |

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

The web app is `web/src`: a page, its style sheet, and `app.ts`, which draws
the views of `MultiListApp`, turns input into its actions, saves its state in
the browser, and sends the requests it asks for. `./gradlew :web:site`
type-checks and compiles it with the TypeScript compiler pinned in
`kotlin-js-store/package-lock.json`, and assembles it with the core library in
`web/build/site`; the server's build includes that site. `web/test/check-page.mjs`
drives the page in headless Chrome against a local server, with two browsers
sharing a checklist. It runs with `./gradlew :tests:check` when Chrome or
Chromium is installed (set `CHROME` to its path if it is elsewhere), and is
skipped with a warning otherwise.
