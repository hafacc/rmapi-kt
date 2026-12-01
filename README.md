# rmapi-kt

[![build](https://github.com/hafacc/rmapi/actions/workflows/build.yml/badge.svg)](https://github.com/hafacc/rmapi/actions/workflows/build.yml)
[![jitpack](https://jitpack.io/v/hafacc/rmapi-kt.svg)](https://jitpack.io/#hafacc/rmapi-kt)
[![license](https://img.shields.io/github/license/hafacc/rmapi-kt)](LICENSE)

Android client for the reMarkable cloud: documents, folders, an offline library that syncs,
and `.rm` pages read, edited and merged.
Every operation runs through [rmapi-rs](https://github.com/hafacc/rmapi/tree/main/rust), the Rust
core, so it behaves as rmapi-rs and [rmapi-js](https://github.com/hafacc/rmapi/tree/main/js) do.

> This repository is the `kotlin` submodule of [rmapi](https://github.com/hafacc/rmapi), where
> rmapi-kt is developed, built, tested and released. It exists so JitPack can build rmapi-kt
> from its version tags. Open issues and pull requests in rmapi.

## Installing

From [JitPack](https://jitpack.io/#hafacc/rmapi-kt), which builds it from a tag of this
repository:

```kotlin
repositories {
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.hafacc.rmapi-kt:rmapi-kt:<version>")
    // a fake account for tests on a device or emulator, where the core runs
    androidTestImplementation("com.github.hafacc.rmapi-kt:rmapi-kt-testing:<version>")
}
```

It is an Android library (`minSdk` 35) carrying the core for `arm64-v8a` and `x86_64`.
Everything is in the package `cc.hafa.rmapikt` and the packages under it.

The published package is Android-only: a JVM project, or an app's JVM unit tests, fails to
resolve it with no matching variant. rmapi-kt-testing, a JVM jar, resolves only in Android
configurations for the same reason. Tests off a device build against a local checkout of
rmapi instead (see Building).

## Usage

Register once with a code from <https://my.remarkable.com/device/desktop/connect> and keep
the `DeviceToken`, which does not expire. `Client(device)` makes a client of it without going
online; the first call that needs a session fetches one, and the client renews the session when
it runs out.

```kotlin
val device = DeviceToken.register(ConnectCode.parse("abcdefgh"), DeviceDescription.MOBILE_ANDROID)
// save device.reveal(), and read it back later with DeviceToken.parse
val client = Client(device)

val listing = client.listItems()
for (listed in listing.items) {
    println("${listed.metadata.name} (${listed.item.kind})")
}

val folder = client.createFolder("reading")
val paper = client.createDocument(
    "a paper",
    DocumentBody.Given(Body.File("/path/to/paper.pdf"), BodyKind.PDF),
    Destination.Folder(folder),
)
```

An item is named by an `ItemRef`: its id and the hash of the state it was read at. An edit
takes the reference and fails if the item changed since, and an edit that keeps the item
returns its new reference. A reference has its kind as a type, `DocumentRef`, `FolderRef` or
`TemplateRef`, so a page call does not compile with a folder's.

`metadata`, `content` and `template` read an item's `.metadata`, its `.content`, and a
template's `.template`; `page`, `pageData`, `pageMetadata` and `highlights` read a document's
page and its other page files. Each is a `ClientFile`, held with the client and the item's
reference, and is the file it holds, so its own setters edit it, each recording a timed edit.
`push` writes the edits in one root write and moves `item` on; once pushed, the file holds what
was written, so it can be edited and pushed again. Edits are timed by the system's clock. When the
account's file changed since the read, `push(OnConflict.FAIL)` throws
`PushException.HashChanged`, whose `currentOf(item)` is the newer reference, and
`push(OnConflict.MERGE)` reads the newer file, merges the edits onto it with the file's `merge`,
and pushes that. `pull` makes that merge alone, and the file's own `merge(newer)` takes in a
newer copy at hand, changing the file in place. A failed push or pull leaves the file and
`item` as they were, and `intoInner()` gives the item's reference and the file, no longer held,
with the page's id between them for a page, its layer names or its highlights; the object it was
called on then refuses every call.
`client.batch()` collects files of any items with `add` and `extend`, refusing a file of
another client or a second copy of one at once; its `push` writes them in one root write, all
or none, such as a `.content` that adds a page with the `blankPage` of that page, and its `pull`
pulls them from one read. `client.pushAll(files)` and `pullAll(files)` do the same for a list.
`putMetadata`, `putContent`, `putTemplate` and the other `put` calls write a file given whole.

```kotlin
val content = client.content(paper)
content.addPage(PagePosition.END)
content.addTag("work")
val item = content.push(OnConflict.MERGE)
```

### The offline library

`Library.load` keeps the whole account on the device. An edit shows at once and waits until
`sync` sends it; the library saves itself through the platform's `StateStore`, so edits outlive
the process. A document's page is edited inside `open`, which merges the page back when the
block ends. A template's `definition()` reads its `.template`, offline once a sync stored it,
and `putDefinition` queues the edits made with its setters; `createTemplate` on the root, the
trash or a folder makes a new one.

```kotlin
val platform = OkHttpPlatform(
    store = FileBlobStore.forAccount(context.filesDir, device.account),
    state = FileStateStore.forAccount(context.filesDir, device.account),
)
val library = Library.load(Client(device, platform))
library.sync()

val notes = library.root().children().filterIsInstance<Document>().first { it.name == "notes" }
notes.pages().first().open(DeviceModel.RM110) { page ->
    page.edit().drawingLayer().addStroke(NewStroke(Pen.FINELINER_2, Color.BLACK, points))
}
library.sync()

library.changes().collect { version -> showEntries(library.entries()) }
```

`forAccount` keeps the blobs in `<directory>/<account>/blobs` and the saved state in
`<directory>/<account>/state`, where `<account>` is `device.account.storageName`, the hex
SHA-256 of the account's id, so another account signed in on the device sees none of it.

A PDF or EPUB the tablet never laid out lists no page ids: `pages()` gives a page with no `id`
for each page of its file, which reads but takes no edits until `setPages`, `setPageCount` or
`givePageIds` gives the document ids. A page's `highlights()` and `template()` say what to draw
under its ink. `storeFiles()` fetches an entry's files so they read offline, and a document's
`archive()` zips it with its unsent edits.

A `LoadException` from `Library.load` leaves the client on its own; its `startFresh()` clears
the saved state and starts an empty library of the client in its place.

`syncUntilSent(timeout)` syncs until every edit made before it is in the account, and
`signOut()` removes what the library saved, and with `forAccount` the account's directory; the
client and every file read through it then refuse further calls, but for a push of files with no
edits, which succeeds and sends nothing, and a `notifications()` collection still running ends,
failing as unauthorized; until then it reconnects by itself and says so with
`Notification.Reconnected`. A library loaded with a client of another device, as after signing
in again, starts empty in place of what the old sign-in saved, whose unsent edits cannot be sent
from the new one, and keeps the blobs.

Calls that are not `suspend`, such as `Page.read`, `layers()` and `entries()`, run on the
calling thread, so keep large pages and listings off the main thread.

### Pages

`Page.read(bytes)` reads a `.rm` page of version 3, 5 or 6: its layers, strokes, highlights and
text. `changesSince(version)` says what a page shows differently since a version. A page on
its own is edited with `editAs(installId)` (`InstallId.mint` makes an id) and written with
`toBytes()`; `merge` puts one copy's edits on another copy of the page. A version 3 or 5 page is
read only; `legacy()` gives its layers of strokes as the file stores them. Under a version 6 page,
`BlocksPage` in `files.page.blocks` holds every block of the file, written back byte for byte,
and `resolve()` gives the scene they show; `Page.fromBlocks` makes an editable page of them
(rmapi-rs's `add_stroke_from`, which draws a copy of a blocks stroke, has no counterpart). A
damaged page reads, shows nothing, and says why in `damage`, a `ResolveException` naming the
item it stopped at. `frame(orientation, over)` carries a page's coordinates onto the page as a
reader shows it, and `Stroke.points()` gives each point in the same units whichever its encoding.

A page keeps its strokes in native memory, which the garbage collector does not see, so it may
free a dropped page late. `close()` (or `use { }`) frees it at once, as a cache should when it
drops a page; closing is optional. Files, clients and libraries close the same way, and every
later call on a closed one throws `IllegalStateException`.

`client.page(document, pageId)` fetches a page as a `ClientPage`, edited with `edit()` as the
client and held until it is closed, so `use { }` it; `push` writes it back, merging onto the
account's copy with `OnConflict.MERGE`. `blankPage` and `adopt` hold a new page or a copy of
one made elsewhere to push the same way, or in a batch alongside the `.content` that adds it,
and `putPage` writes a page given whole.

### Templates

`PageTemplate.parse` reads the name a page's `.content` gives its template, and
`Template.builtIn` has rmapi's version of each of the tablet's papers, upright and landscape.
`layout` works it out on the page's size into the lines, shapes and text to draw, and
`Library.templateDrawing` does the same for a library page's template, the account's own
templates too.

```kotlin
val named = libraryPage.template()
if (named != null) {
    val size = page.size(document.content().orientation)
    library.templateDrawing(named, size)?.marks?.forEach(::draw)
}
```

rmapi does not draw the marks. To draw them as the tablet does, set text in
[IBM Plex Sans](https://github.com/IBM/plex), bold where `bold` is set: it is free under the
Open Font License, and near reMarkable Sans, whose widths place the text. Stroke with
`Paint.Cap.SQUARE` and `Paint.Join.BEVEL`, as the tablet does, dashed by `dash`; a stroke width
of 0 is the thinnest line the screen can draw, as `Paint` takes it. Hairlines come out 0.5
pixels wide in gray `#c0c0c0`.

### Errors

Each call throws the exception family of its Rust error, such as `ItemException`,
`MoveException` or `SyncException`, a sealed class with the core's variants. Every one is an
`RmapiException` with `status`, `isOffline`, `isUnauthorized` and `isTransient`. A bad id,
token or code given to a `parse` throws an `IllegalArgumentException`: `ParseIdException`,
`ParseHashException`, `TokenException` or `ConnectCodeException`. A refused page merge or a
sync conflict names what it stopped at: the item, the part of the page, or the
`AuthorException` or `ResolveException` inside it. A library call throws its own family:
`ContentException` for the `.content`, `PageException` and `OpenPageException` for reading and
opening a page, and `DefinitionException`, `DrawingException` or `ExportException`.

### Platform

`OkHttpPlatform` supplies http, hashing, the notification socket, a `BlobStore` for bodies
and pages (`HandoffBlobStore` by default, which keeps a body only until it is read; a library
needs `MemoryBlobStore` or `FileBlobStore`), and a `StateStore`
(`MemoryStateStore` or `FileStateStore`) for the library's saved state. Implement `Platform`,
or wrap one with `by`, to change any of it.

### Testing

`FakeCloud`, in rmapi-kt-testing, is the Rust core's in-memory account, the one rmapi-rs and
rmapi-js test against: seed it, point a client at it with `options()` and `platform()`, whose
requests its `httpClient` answers with no network, read back what was written, count and log
the traffic, and make requests fail. It answers only a request that carries a session, such as
`newSession()`, and its tokens name `DEVICE_ID` and `ACCOUNT_ID` unless told otherwise.
`Failures` builds rmapi-kt's exceptions for a test's own fakes; `Failures.store(error)` is a
store failure whose `storeError()` is `error`.

```kotlin
FakeCloud().use { cloud ->
    cloud.seed { folder("reading") }
    val client = Client.fromSession(cloud.newSession(), cloud.platform(), cloud.options())
    client.createFolder("papers")
    check(cloud.items().map { it.name }.sorted() == listOf("papers", "reading"))
}
```

## Building

This is a Gradle build, checked out as `kotlin` in the [rmapi](https://github.com/hafacc/rmapi)
monorepo, whose `testdata` its tests read. `lib` is rmapi-kt;
it builds [`ffi`](ffi), the uniffi bindings over the [Rust core](https://github.com/hafacc/rmapi/tree/main/rust) and a cargo
workspace of their own, and generates its Kotlin from the built library, so it needs a Rust
toolchain. `testing` is rmapi-kt-testing. Its fake cloud, in [`ffi/testing`](ffi/testing), is a
native library of its own, which `lib` builds and generates the bindings of beside its own, so
rmapi-kt's library carries no test code; only rmapi-kt-testing ships it.

```sh
./gradlew build -Prmapi.android=false   # the JVM target: tests, detekt and the docs
```

The JVM target is for the tests and benchmarks only and is not published; a project's own JVM
tests can use it from a checkout, with the host libraries in `lib/build/generated/jvmNatives`
on their classpath. The Android target
is built where the NDK named by `rmapi.ndkVersion` in `gradle.properties` is installed, found
through `sdk.dir` in `local.properties`, `ANDROID_HOME` or `ANDROID_SDK_ROOT`, with
cargo-ndk 4.1.2:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --locked --version 4.1.2
./gradlew :lib:assembleAndroidMain
ANDROID_SERIAL=emulator-5554 ./gradlew :lib:connectedAndroidDeviceTest -Prmapi.abis=arm64-v8a
```

`-Prmapi.real=true` runs a read-only check against the account of a real device token.

### Benchmarks

```sh
./gradlew :lib:jvmBench -Prmapi.cargoProfile=release      # client and page codec
./gradlew :lib:jvmPageBench -Prmapi.cargoProfile=release  # open pages and listings
./gradlew :lib:jvmNetBench -Prmapi.cargoProfile=release   # over a simulated network
```

`-Prmapi.benchOnly=<prefix>` picks scenarios. Every scenario runs against `FakeCloud`'s sample
account, and its figures leave out the cloud. A timing run answers a read of a blob it answered
before from a copy kept in Kotlin, far cheaper than a call into the Rust cloud; then the processor
time and Java heap each answer took on its thread, and the wall time while any request was being
answered, come off each figure. The network scenarios are the operations of [`../bench/network.json`](../bench/network.json),
which every client runs, and the benchmark fails when a request count differs from the file's.
The results land in `lib/build/bench`, and `bench/results` holds this version's. On a device,
`BenchDeviceTest` runs the same scenarios with
`-Pandroid.testInstrumentationRunnerArguments.rmapi.bench=true` (or `rmapi.pageBench`, or
`rmapi.netBench` after pushing `bench/network.json` and `testdata/rm` beside the pages) and logs
them under the tag `RmapiBench`; there the allocation figures still count the cloud's, since
Android does not count a thread's allocation.

## License

MIT
