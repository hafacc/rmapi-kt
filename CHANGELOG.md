# Changelog

All notable changes to rmapi-kt are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/spec/v2.0.0.html). Releases 0.8.0 to 0.8.2 were tagged
`rmapi-kt-v<version>` in `hafacc/rmapi` and are listed on that repository's releases page.

## [Unreleased]

## [0.9.1] - 2026-12-07

- Changed: `createDocument` with `Body.Bytes` that carry their hashes sends them without
  reading the bytes to hash them again, as it already did for `Body.File`.
- **Breaking:** `Platform.lending` takes the `Body.Bytes` to lend, so it can use their hashes;
  a platform that overrides or calls it passes the body instead of its bytes:

  | before | after |
  |---|---|
  | `lending(bytes: ByteArray, block)` | `lending(body: Body.Bytes, block)` |

## [0.9.0] - 2026-12-03

- **Breaking:** rmapi-kt is published from `hafacc/rmapi-kt` again, tagged with its plain
  version, so its JitPack coordinates change:

  | before | after |
  |---|---|
  | `implementation("com.github.hafacc.rmapi:rmapi-kt:rmapi-kt-v0.8.2")` | `implementation("com.github.hafacc.rmapi-kt:rmapi-kt:<version>")` |
  | `implementation("com.github.hafacc.rmapi:rmapi-kt-testing:rmapi-kt-v0.8.2")` | `implementation("com.github.hafacc.rmapi-kt:rmapi-kt-testing:<version>")` |

## [0.8.2] - 2026-12-01

- Fixed: an Android app still crashed on start with 0.8.1 from JitPack, which dropped that
  release's fix; Gradle now resolves JNA to its Android library.

## [0.8.1] - 2026-12-01

- Fixed: an Android app crashed on start, because Gradle resolved JNA, which rmapi-kt calls
  the Rust core through, to its desktop jar instead of its Android library.

## [0.8.0] - 2026-12-01

- **Breaking:** every operation now runs through the Rust core, rmapi-rs, so rmapi-kt reads,
  writes, merges and syncs exactly as rmapi-rs and rmapi-js do. The API follows rmapi-rs, as
  suspend functions, Flows and exceptions; the items below give each change.
- **Breaking:** rmapi-kt is an Android library. It ships the core for `arm64-v8a` and
  `x86_64`, needs `minSdk` 35 (was 21), and has no desktop JVM build: a JVM project, or an
  app's JVM unit tests, fails to resolve it with no matching variant, and tests off a device
  build against a local checkout of rmapi instead. rmapi-kt-testing resolves only in Android
  configurations, such as `androidTestImplementation`, and carries the fake account as a
  native library of its own, so an app's release build ships none of it.
- **Breaking:** the package is now `cc.hafa.rmapikt` (was `io.hafa.rmapikt`), and rmapi-kt
  now lives in the `hafacc/rmapi` monorepo, so its JitPack coordinates and tags change:

  | before | after |
  |---|---|
  | `import io.hafa.rmapikt.*` | `import cc.hafa.rmapikt.*` |
  | `implementation("com.github.hafacc:rmapi-kt:0.7.0")` | `implementation("com.github.hafacc.rmapi:rmapi-kt:rmapi-kt-v<version>")` |
- **Breaking:** `RemarkableClient` is now `Client`, made with `Client(deviceToken)`, which
  makes no request, fetches a session on the first call that needs one (throwing that
  fetch's error if it fails) and renews it by itself, or `Client.fromSession(sessionToken)`.
  Tokens, ids and hashes are types (`DeviceToken`, `SessionToken`, `ItemId`, `PageId`,
  `FileHash`), read with their `parse`; `DeviceToken.parse` needs the token's `device-id`
  and `auth0-userid` claims, and `deviceToken.account` is the `AccountId` the second names.
  `register(code, …)` and `auth(token)` are now
  `DeviceToken.register(ConnectCode.parse(code), …)` and `SessionToken.fetch(deviceToken)`.
- **Breaking:** an `ItemRef` has its kind as a type, `DocumentRef`, `FolderRef` or
  `TemplateRef`, so a call that takes a document's reference does not compile with a
  folder's. `listItems` and `listItemsWithContent` give typed references; `checkDocument`,
  `checkFolder` and `checkTemplate` type one made with `ItemRef.of(id, hash)`.
- **Breaking:** `.metadata`, `.content` and `.template` are read and written whole, with
  recorded edits:

  | before | after |
  |---|---|
  | `getMetadata(ref)` / `setMetadata(ref, metadata)` | `metadata(ref)`, its setters, then `push()` |
  | `getDocumentContent(ref)` / `setDocumentContent(ref, content)` | `content(ref)`, its setters, then `push()` |
  | `getTemplate` / `setTemplate` | `template(ref)`, its setters, then `push()` |

  `metadata`, `content`, `template`, `page`, `pageData`, `pageMetadata` and `highlights`
  return a `ClientFile`: the file, held with the client and the item's reference, `item`.
  Each is the file it holds, so its own setters edit it: a `ClientMetadata` is a `Metadata`,
  `content` gives the `ClientDocumentContent`, `ClientFolderContent` or
  `ClientTemplateContent` of the reference's kind (a `ClientContent` for a reference of no
  known kind), a `ClientTemplate` is a `Template`, a `ClientPage` a page, and a
  `ClientPageData`, `ClientPageMetadata` or `ClientHighlights` a `PageData`, `PageMetadata`
  or `PageHighlights`; a document or page without one reads as an empty file. `push` writes
  the edits in one root write and returns the item's new reference, which `item` then holds,
  and the file then holds what was written, with no edits, so it can be edited and pushed
  again; a push of a file with no edits writes nothing and succeeds, whatever the account
  holds, leaving the file as it was, alone or in a `Batch`. A push that loses to another
  client throws `PushException.HashChanged` with the item's new reference;
  `push(OnConflict.MERGE)` reads the newer file, merges the edits onto it as the file's
  `merge` does, and pushes that, up to `ClientOptions.maxGenerationRetries` times, and
  throws `PushException.Merge` for edits that cannot be merged. `pull` makes that merge
  alone, without a write, and throws a `PullException`, which has only a pull's cases:
  `Account`, `NotFound` and `Merge`. The file's own `merge` takes in a newer copy at hand. A
  failed push or pull leaves the file and `item` as they were. Each one's `intoInner()`
  gives the item's reference and the file, no longer held with the client, and a
  `ClientPage`, `ClientPageMetadata` or `ClientHighlights` a `Triple` with the page's id
  between them; every call on the object it was called on then throws
  `IllegalStateException`, and its `toString` shows it as not held. Once a file is closed,
  every call on it throws `IllegalStateException`. `client.batch()` starts a `Batch` of
  files of any items: `add` and `extend` throw `AddException.OtherClient` for a file read
  through another client and `AddException.FileTwice` for one file twice, or two copies of
  one, at once, leaving the batch as it was; its `push(onConflict)` writes them all in one
  root write, all or none, and its `pull()` pulls them all from one read of the root. A
  batch is pushed or pulled once; a later `add`, `extend`, `push` or `pull` of it throws
  `IllegalStateException`. `client.pushAll(files, onConflict)` and `pullAll(files)` are
  shorthand for a batch of a list. `putMetadata`, `putContent`, `putTemplate`,
  `putPageData`, `putPageMetadata` and `putHighlights` write a file given whole, as
  `push(OnConflict.FAIL)` does: each fails when the account's copy of that file changed
  since the read, whatever else of the item changed, and then holds what was written.
  `putManyPageMetadata` and `putManyHighlights` write the files of many pages of a document
  in one root write, and throw `PutPageException.FileTwice`, with the document's `id` and
  the page's `file`, for one file object under two pages, writing nothing. Numbers keep the
  text they were read with (`JsonNumber`), so a file written back holds the same numbers.
- **Breaking:** other renamed calls:

  | before | after |
  |---|---|
  | `getPdf(ref, sink)` / `getEpub(ref, sink)` | `body(ref, sink, BodyKind.PDF)` / `body(ref, sink, BodyKind.EPUB)` |
  | `putPdf(name, bytes, options)` / `uploadPdf` | `createDocument(name, DocumentBody.Given(Body.Bytes(bytes), BodyKind.PDF), destination, options)` |
  | `putFolder(name)` | `createFolder(name)` |
  | `move(ref, parent)` | `moveTo(ref, Destination.Folder(folder))`, or `Destination.Root` / `Destination.Trash` |
  | `bulkMove` / `bulkTrash` / `bulkPurge` | `moveMany` / `trashMany` / `purgeMany`, returning a `ManyResult` |
  | `getPagedata` / `setPagedata` | `pageData` / `putPageData` |
  | `getHighlights` / `getPageMetadata` | `highlights` / `allHighlights` and `pageMetadata` / `allPageMetadata`, each held with its page's `id` |
  | `exportArchive(ref, sink)` / `importArchive` | `documentArchive(ref)` / `createDocumentFromArchive` |
  | `refreshRoot()` | `refresh()` |
  | `dumpCache` / `loadCache` / `clearCache` | the same on `client.raw` |
- **Breaking:** a page is the core's page model rather than `.rm` blocks.
  `parseRmFile(bytes)` is now `Page.read(bytes)`, which reads versions 3, 5 and 6 and writes
  version 6. A page shows its layers, strokes, highlights and text, and `changesSince` says
  what changed since a version. A page read on its own is edited with `editAs(installId)`,
  and `InstallId.mint` makes an id; `mergePages(a, b)` is now
  `Page.read(a).merge(Page.read(b))`, which changes the first page in place. The raw blocks
  (`RmBlock`) are now `BlocksPage` in `cc.hafa.rmapikt.files.page.blocks`; `CPages` is gone.
  Typed text's width setting is a `TextWidth` code, as a paragraph's is a `ParagraphStyle`,
  with `NARROW`, `MEDIUM` and `WIDE` named; a page keeps a code it does not know, and lays
  the text out as `WIDE` does. `setWidth` and `setParagraphStyle` throw
  `IllegalArgumentException` for a code outside 0 to 255, which the file cannot store.
- **Breaking:** `getPage` / `setPage` are now `page` and `push`, or `putPage` for a page
  given whole. `page` returns a `ClientPage` to edit with `edit()` as the client, held until
  it is closed (`use { }`); asking for the same page again throws `AlreadyOpenException`
  until then. `push(OnConflict.MERGE)` merges the edits onto the account's copy when it
  changed. `blankPage` and `adopt` hold a new page, or a copy of one made elsewhere, to push
  the same way, as a page the document lists or one a `.content` pushed with it in a `Batch`
  lists. `putPage` throws `PutPageException.HashChanged` when the document changed.
- **Breaking:** exceptions follow the core's error families, a sealed class each with the
  core's variant names (`ItemException`, `PushException`, `MoveException`,
  `CreateDocumentException` for `createDocument`, `CreateException` for `createFolder` and
  `createTemplate`, `SyncException`, …). Each is an `RmapiException` with `status`,
  `isOffline`, `isUnauthorized` and `isTransient`, and a failed request is an
  `AccountException`. A failure of the blob or state store is `AccountException.Store`, not
  an offline one. Every store failure's message includes what the store threw, and that
  exception itself, unchanged, is the cause of the variant that names it and what
  `storeError()` gives on any exception it is behind, including one thrown while a download
  is written to the store or a body is read back from it. A failure to read a body back from
  the store in `Client.body` is a `BodyException.Account` holding an `AccountException.Store`.
  A blob the store does not hold is no store failure, so `storeError()` never returns one
  for it: creating a document from a `StoredDocumentBody` the store lost throws
  `CreateDocumentException.Unavailable` with its `hash`, `Client.body` throws
  `BodyException.Unavailable` when the store drops the body before reading it back, and a
  library sync gives up a document whose body the store lost as a `LostReason.NO_BODY`
  edit.
- **Breaking:** `notifications()` is a `Flow<Notification>` that closes its socket when it
  is canceled: `Notification.Synced` holds a `SyncEvent`, and the flow reconnects by itself
  when the socket drops, waiting longer after each failed try, and says so with
  `Notification.Reconnected`, after which events missed meanwhile are not sent. A
  `SyncEvent`'s `event` is a `SyncEventKind`, and `isFrom(device)` says whether that device
  made the change; `sourceDeviceID` is now `sourceDeviceId` and `messageid` `messageId`.
- **Breaking:** the test account `MockCloud` (`testFixtures`) is now `FakeCloud` in
  `com.github.hafacc.rmapi:rmapi-kt-testing`: the Rust core's in-memory account, the one
  rmapi-rs and rmapi-js test against, which answers a client through its own OkHttp client
  with no server or network. It seeds items as another device would, reads back what a
  client wrote, counts and logs requests, and fails requests, sockets and sessions on
  demand; its tokens name the device `DEVICE_ID` of the account `ACCOUNT_ID` unless told
  otherwise, and it answers only requests that carry a session. `Failures` builds
  rmapi-kt's exceptions in a test; `Failures.store` and `Failures.syncStore` take what the
  store threw, which `storeError()` then gives back.
- Added the offline library: `Library.load(client)` keeps the whole account on the device,
  edits it offline, saves itself through the platform's `StateStore` (`MemoryStateStore` or
  `FileStateStore`), loads a saved library offline, and merges with the account on `sync`.
  Its root, trash and folders list their `children` and create items; each item is renamed,
  moved, starred, tagged, trashed, restored and purged through its own calls; a document's
  page is edited inside `page.open(model) { }`, which merges it when the block ends, and a
  document's `lastOpenedIndex` is the place in the page order of the page the reader was
  last on, which the suspending `setLastOpenedIndex` sets, even past the pages the document
  lists so far, such as a PDF the tablet has not opened yet; an EPUB without a PDF or page
  list that lists too few page ids first gets ids up to that page, keeping those it lists,
  since the tablet ignores a last-opened page past an EPUB's ids. `changes()` is a Flow of
  the library's versions, `syncUntilSent` syncs until every edit is sent, and `signOut`
  removes what the library saved. `FileBlobStore.forAccount(directory, device.account)` and
  `FileStateStore.forAccount` keep each account's blobs and saved state in a directory of
  its own under `directory`, named by `AccountId.storageName`, which `signOut` removes.
  After `signOut`, a push of files read through its client with no edits, alone or in a
  `Batch`, still succeeds and sends nothing, a push with edits or a pull throws
  `IllegalStateException`, as the client's calls do, and the client forgets its session and
  device token, so a `RawClient` taken from it earlier fails as unauthorized, and a
  `notifications()` collection still running ends, failing as unauthorized. A library loaded
  with a client of another device, as after signing in again, starts empty in place of the
  old sign-in's saved state, whose unsent edits cannot be sent from the new one, and keeps
  the blobs.
- Added templates to the offline library. A library lists the account's templates as
  `LibraryTemplate` entries, found by `library.template(id)`, moved, renamed, starred,
  trashed, restored and purged like documents and folders. `definition()` reads its
  `.template` as a `files.Template` with the edits not yet sent, offline once a sync stored
  it, and `putDefinition(definition)` queues the edits made with its setters; a sync merges
  them with the account's copy field by field, where the later change of a field wins. An
  edit that loses to a later one the library already has is not queued, and the next sync's
  `overwritten` lists the fields both changed. A template's name and its definition's name
  are kept the same: a rename names the definition, a definition put with a new name renames
  the template, and the client's `rename` and `putTemplate` do the same. `definition()` of a
  template the account lists no `.template` for throws `DefinitionException.NoDefinition`.
  `createTemplate(definition)` on the root, the trash or a folder makes one named as the
  definition names itself. A template has no tags, so its `tags` is empty, and `addTag` and
  `removeTag` are on `Document` and `Folder` only. A conflict on a definition names
  `EditableFile.Template`.
- Added `tags` on a library entry, and `tags()` on a `DocumentPage`: its tags with the edits
  not yet sent, at once after each edit. `accountTags()` gives an entry's tags as the
  account last listed them.
- Added `unreadable` on a library entry: an item a sync cannot read, for a file that is
  missing, lost or does not parse, is still shown, as it was last read, or, if it was never
  read, with the name, folder, star and files its `.metadata` and file list give. Its edits
  wait, and each sync reads it again until it reads.
- Added `Page.contentBounds`, the smallest rectangle holding a page's strokes but the
  erasers', each grown by half its greatest width, its highlights and its typed text, whose
  height is estimated and may be taller than the tablet draws it, leaving out any that
  reaches a coordinate that is not a finite number. Its `maxY` is the height to give
  `PageSize.scrolled` for a page scrolled past its screen.
- `Page`, `Metadata`, each `Content`, `Template`, `PageData`, `PageMetadata`,
  `PageHighlights`, `StoredDocumentBody`, the raw indexes, blobs and client, `Client` and
  `Library` are `AutoCloseable`: `close()` frees their native memory at once, which the
  garbage collector would free late since it does not see its size, and every later call
  throws `IllegalStateException`. Closing is optional. A library's `close()` closes its
  client too, without signing out, and keeps what it last saved for a later `Library.load`.
- An edited or merged version 6 page is written as a tablet writes it: its blocks in the
  order their ids were made, whichever install made them, and its typed text in reading
  order, split as a tablet splits it, so text typed here as on a tablet gives the same file.
- Added `Client.createTemplate(template, destination)`, which makes a template from a
  definition and returns its `TemplateRef`.
- Added `restoreInto`, `purgeAll`, `star` and the kind checks to `Client`, and `Client.raw`
  for the protocol's own operations. `purgeAll` and `purgeTrash` return the ids they purged.
  `Client.purgeTrashItems(ids)` deletes exactly those items, each in the trash, in one root
  write, and `Trash.purgeItems(ids)` queues them together; each throws, deleting nothing,
  `PurgeItemsException` or `PurgeException` (`NotFound` or `NotHeld`, and `NotInTrash`) for
  an id not in the trash.
- Added the `Platform` interface, which supplies http, hashing, the blob store, the state
  store and the notification socket. `OkHttpPlatform` is the default, its store a
  `HandoffBlobStore` that keeps a body `Client.body` downloads only until it is read; a
  library needs `MemoryBlobStore` or `FileBlobStore`, and `Library.load` refuses a
  `HandoffBlobStore`. pdf and epub bodies are sent from the store and never cross into the
  core. A platform's `upload` and `hash` throw `UnavailableException`, which is not an
  `IOException`, when the store does not hold the stored blob named.
- Added `Template.layout(size)`, which works a template out for a page of a `PageSize`,
  `PageSize(width, height)` for the screen as the page stands and `.scrolled(pageHeight)`
  for a page grown taller, each throwing `IllegalArgumentException` for a size no page could
  have, into a `TemplateDrawing`: shapes of `PathStep`s with their dash pattern, stroke
  width and `0xAARRGGBB` colors, and text at its baseline with its size, weight and color.
  Text widths are the tablet's own; IBM Plex Sans is a free font near the tablet's to draw
  the text in. The template's sizes are the upright screen's and its repeats fill the whole
  page, so a template on a page scrolled taller than the screen lines up as on the tablet.
  For a page of a landscape notebook pass `Page.paperSize` swapped: the drawing is the
  upright one moved to the middle of the wider page, as the tablet draws it. A template that
  cannot be laid out, holds a value too large to draw, or takes far more work than any paper
  does throws a `LayoutException`.
- Added `PageTemplate.parse(name)`, which reads the template name a page holds as one of the
  tablet's papers, an account template, or `PageTemplate.OnTablet` for any other name, a
  template only the tablet has, such as `P Grid`, and `Template.builtIn(paper)`, rmapi's own version
  of every one of the tablet's papers, upright and landscape (`LS ...`), drawn as the tablet
  draws them.
- Added `DocumentContent.create(kind)`, the `.content` of an empty document of that kind
  with the tablet's defaults, and a `readAt` to the `parse` of `DocumentContent`,
  `FolderContent`, `TemplateContent` and `Template`: the item's `.metadata` date in epoch
  milliseconds, which a later merge weighs the file's edits against, now when left out.
- Added `PageList.ordered()`, the pages that are not deleted in the order the tablet shows
  them, `LayerId.ROOT`, the page's root that holds its layers, and `FIRST_LAYER_NAME`.
- Added `EditableFile.fileName`, `DeviceToken.device`, `ItemId.mint` and `PageId.mint`, and
  `extension` on `DocumentKind` and `BodyKind` and `mime` on `BodyKind`.
- Added the defaults as constants: `ClientOptions.AUTH_HOST`, `RAW_HOST` and `UPLOAD_HOST`,
  and `ArchiveOptions.DEFAULT_MAX_BYTES`.
- Added `extra` to `SyncEvent` and `SyncEventAttributes`, which keep the keys of a
  notification no field reads.
- Added `get`, `lists`, `retain` and `refs` to `RootIndex`, `get` and `role` to `ItemIndex`,
  and `StagedBlob.name`.
- Added a `RawClient` made on its own, `RawClient(deviceToken)` or
  `RawClient.fromSession(sessionToken)`, and `RawClient.setSession`.
- Added `Content.parse(bytes, kind)`, which reads the `.content` of an item of that kind.
- `Template.supportedScreens` is a list of `SupportedScreen` (`Rm2`, `RmPaperPro`, or
  `Other` for a screen this version has no name for, written back as read) in place of text.
- A bad id, hash, token or connect code given to a `parse` throws `ParseIdException`,
  `ParseHashException`, `TokenException` (`NotAJwt`, `NoDeviceId`, `NoAccount`) or
  `ConnectCodeException` with the length `found`, each still an `IllegalArgumentException`.
- A refused page merge says what it stopped at: `MergeException.Values` and `Neighbors` name
  the item and its sequence, `Differs` names the part of the page, and `Authors` and
  `Unresolved` hold the `AuthorException` or `ResolveException` inside. A sync conflict's
  `ConflictReason.Page`, `Unresolved` and `Content` hold the same exceptions, and a
  `ContentConflict`; `ContentMergeException.Authors` holds its `AuthorException` too. These
  exceptions compare equal when they name the same failure, so two reads of the same
  conflicts are equal.
- A page's own failures hold what they name: `EditException.Authors` holds its
  `AuthorException`, and `LayerException.Damaged` and `TextException.Damaged` the
  `ResolveException` that left the page without an order, where that is the damage. A
  damaged page's `damage` is that `ResolveException`.
- Added `BlocksPage` in `cc.hafa.rmapikt.files.page.blocks`: every block of a version 6 page
  as it is stored, written back byte for byte by `toBytes()`. `resolve()` gives the `Scene`
  the blocks show, and `sequence(node)` a node's items in order; both throw a
  `ResolveException` for blocks that give no order. A `BlocksPage` is a value: `withBlocks`
  gives one with other blocks. A number a block cannot store, such as an author number past
  255 in a `CrdtId`, throws `IllegalArgumentException` where it is made rather than being
  written as another number. `PageView.toBlocks()` gives a page's blocks, and
  `Page.fromBlocks` makes an editable page of them.
- Added `PageView.legacy()`, a version 3 or 5 page's layers of strokes as the file has them,
  as a `LegacyPage` whose `toBytes()` writes it back.
- Added `MAX_NESTING`, `MAX_BLOCKS` and `MAX_TEXT_CHARS`: how deep a page may nest, how many
  blocks it may hold, and how many characters of typed text it may show.
- Added a `since` to `Library.changes`: given the version of an `Entries` or `Changes` read
  earlier, the flow first says of any change made after that read, which a collection
  started later would otherwise miss.
- Until a push, pull or put of a file returns (`push`, `pull`, `pushAll`, `pullAll`, a
  `Batch`'s `push` and `pull`, `setPageCount`, `putMetadata`, `putContent`, `putTemplate`,
  `putPageData`, `putPageMetadata`, `putHighlights`, `putDefinition`), a setter of that file
  or another push, pull or put of it throws `IllegalStateException`.
- The bytes a `BlocksPage`, `LegacyPage`, `Block`, `Unparsed`, `UnparsedItem` or `AuthorId`
  holds are an okio `ByteString`, so they cannot be changed after the value is made.
- A number a file stores unsigned cannot be negative: `SequenceItem.deletedLength`, the
  `PageInfo` counts, `TextRun.format`, the `start` and `length` of a `Highlight` and
  `WireHighlight`, `PaperSize` and `LegacyStroke`'s reserved words are a `Long` checked to
  fit in 32 bits; `ItemFile.size`, `IndexEntry` and `RootEntry`'s `size`, `StagedBlob.size`
  and `RawClient.download` are a `ULong`, their `subfiles` a `UInt`, and `DrawnId.counter` a
  `ULong`. A negative time, page index, line height, margin, count or schema version given
  to a setter or an options class throws `IllegalArgumentException`.
- A block of a `BlocksPage` the core cannot write throws `IllegalArgumentException` from
  `toBytes`, `resolve` and `sequence`.
- Added `CopyException.Other`, for a local copy failure of a kind this version does not
  name.
- Added `RawClient.upload(staged)`, which sends one staged blob.
- Added `DocumentContent.setPages(ids)`, which gives a PDF or EPUB without a page list
  (`cPages`) its page ids as the reMarkable Mac app does: it writes `pages`, a
  `redirectionPageMap` of `0..n`, and `pageCount` and `originalPageCount` of `n`. In the
  library, `Document.setPages(ids)` does the same and syncs it.
- Added `setPageCount(count)` on a `ClientDocumentContent` and the library's
  `Document.setPageCount(count)`, which set an EPUB's page ids to the count a reader laid it
  out in: the ids it lists are kept in order, those past the count dropped, and new ones
  added after. A sync keeps the ids another device gave the account's copy.
- Added `PageCountException`, whose `Account` holds the failed request and `Edit` the
  `ContentEditException`, and the `ContentEditException` kinds `HasPageList` (the document
  has `cPages`), `DuplicatePage` (with the `page` listed twice), `NotEpub` and `HasPdf`. In
  the library, `ContentException.Edit` holds its `ContentEditException` as `error`.
- The page edits (`addPage`, `addPageAfter`, `movePage`, `movePageAfter`, `deletePage`, and
  the library's page calls) work on a document's page list (`cPages`), or on the old
  format's `pages` list of a document without one: a page added maps to -1 in
  `redirectionPageMap`, a page moved or deleted takes its entry with it, and `pageCount`
  keeps counting the ids. A document with neither list throws
  `ContentEditException.NoPageList` until `setPages` or `setPageCount` gives it ids.
- Added a setter on `DocumentContent` for each field it reads: `setFileType`, `setBookInfo`,
  `setExtraMetadata`, `setTags`, `setPageTags`, `setFormatVersion`, `setLastOpenedPage`,
  `setRawPageCount`, `setOriginalPageCount`, `setRawPages`, `setRawPagesNull`,
  `setRedirectionPageMap`, `setSizeInBytes`, `setDummyDocument`, `setTransform`,
  `setKeyboardMetadata` and `setPageList`, and `FolderContent.setTags` and
  `Template.setFormatVersion`. A setter that can leave the file at odds with itself says so
  in its documentation and names the call to prefer, such as `setPages` or `addTag`.
- **Breaking:** `merge(newer)` on `Metadata`, each `Content`, `Template` and a page changes
  the file in place, as a setter does, and returns the names of the fields where its own
  edit replaced a value `newer` set (a page's returns nothing): `val merged =
  older.merge(newer).merged` is now `older.merge(newer)`, then read `older`. `Merged` is
  gone.
- **Breaking:** `PageData`, `PageMetadata` and `PageHighlights` record timed edits like
  `Metadata`: `PageData.setTemplate`/`setTemplates`, `PageMetadata.setLayer`/`setLayers` and
  `PageHighlights.addHighlight`/`removeHighlight`/`setHighlights`, each with `hasEdits`,
  `merge`, `copy` and `toBytes`, and `extra`, `setExtra` and `removeExtra` on the two page
  files. A highlight added or removed is its own edit, which a merge always keeps. They are
  no longer data classes: `PageMetadata(layers, extra)` is now
  `PageMetadata(layers).setExtra(…)`, `PageHighlights(highlights)` is now
  `PageHighlights().setHighlights(highlights)`, and `PageData.parse(text)` / `text()` are
  now `PageData.parse(bytes)` / `toBytes()`. `PageData.setTemplate` sets a page's name or
  adds the page after the last, and throws `IllegalArgumentException` for an index further
  on. `PageData(templates)`, `PageMetadata(layers)` and `PageHighlights()` hold their
  contents as edits of a document or page without the file, so `putPageData`,
  `putPageMetadata`, `putHighlights`, `putManyPageMetadata` and `putManyHighlights` write
  them onto one that lacks it, and throw `PutPageException.HashChanged` or
  `ItemException.HashChanged` only when the account has it.
- `setExtra(key, value)` and `removeExtra(key)` on `Metadata`, each `Content` and `Template`
  set or clear any key: one the file reads sets its field, and they throw
  `IllegalArgumentException`, leaving the file as it was, for a value of the wrong type or
  the removal of a key the file must have.
- A document's `.content` and a `.template` read a field left out or null as a new one has
  it, so `removeExtra` sets such a key back to that, and read a whole number written with a
  fraction, such as `1.0`. A `.content` without `fileType` reads as a notebook on its own,
  and, read through a client or a library, as the kind of the body the item lists.
- A library call throws the family of its own failures: `ContentException` for an edit of a
  `.content` (`Store`, `NotHeld`, `WrongContent`, `PageNotFound`, `OtherDocument`, `Copy`
  and `Edit`), `PageException` for reading a page, `OpenPageException` for opening one, with
  `NoPageIds` and `AlreadyOpen`, `DefinitionException` for a template's definition,
  `DrawingException` for `templateDrawing` and `ExportException` for `archive`.
- A library `DocumentPage` of a PDF or EPUB that lists no page ids has no `id`: `pages()`
  gives one for each page of the file, found by its `index`, which reads and gives its
  highlights but throws `ContentException.Edit` for an edit and
  `OpenPageException.NoPageIds` for `open`. A page's `sourcePage` is the page of the PDF or
  EPUB it shows, and `inkFile` its `.rm` file.
- Added `highlights()` on a library `DocumentPage`, its highlights as `PageHighlight`s, from
  its `.rm` file and from the `.highlights` file older firmware wrote, and `template()`, the
  template it is drawn over. `Library.templateDrawing(template, size)` lays a page's
  template out, an account template as its definition with the edits not yet sent, throwing
  `DrawingException.NotHeld` for one the library does not hold and `DrawingException.OnTablet`
  for a template only the tablet has.
- Added `pageCount`, `needsPageIds`, `givePageIds(count)`, `bodies` and `archive()` on a
  library `Document`; `archive()` gives a zip of the document with its unsent edits, and
  `archive(out)` writes it to an `OutputStream` a file at a time, holding no more than about
  one file at once. `bodies` lists its kinds of body, the EPUB first and then the PDF, and
  `DocumentContent.needsPageIds(bodies)` says for a `.content` what `needsPageIds` says.
- Added `file(name)`, `storeFiles()` and `descendants()` on a library entry, `store()`,
  `isStored()` and `bodyKind` on an `EntryFile`, and `Trash.all()`, everything in the trash
  through its folders.
- Added `startFresh(options)` on the `LoadException` that `Library.load` throws: it clears
  the platform's state store and starts an empty library of the client in its place, once,
  and throws `IllegalStateException` when called again. Added `Library.erase(platform)`,
  which empties a platform's store and saved state with no library loaded.
- Added `PageView.formatVersion`, `screen`, `size(orientation)` and `frame`, which gives a
  `Transform` that carries a page's coordinates onto the page as a reader shows it over a
  notebook (`Over.Notebook`) or a PDF page (`Over.PdfPage`). `Transform.highlightRect` takes
  the same `Rectangle` a `PageHighlight`'s `rectangles` are, and `HighlightRect.toRectangle()`
  makes one from a fragment's. `geometry()` gives these as a `PageGeometry`, and
  `PageGeometry.blank(model)` gives them for a page with no `.rm` file.
- `Stroke.points()` gives each point as a `StrokePoint`, in the same units whichever its
  encoding, and `storedPoints()` the numbers as the page stores them.
- Added `Color.displayRgb`, the color to draw a code in, and `Tool.isEraser` and
  `Tool.isHighlighter`.
- `HighlightFragment`'s `color` is a `Color`, and its `start` and `length` an `Int` that
  cannot be negative.
- A `DocumentContent` reads its fields typed: `cover` is a `CoverPage`, `zoom` a `Zoom`,
  `backgroundFilter` a `BackgroundFilter`, `lineHeight` and `margins` an `Int` or null for
  the default, and `redirectionPageMap` a list of `Int` with null for an added page.
- `PageTemplate`'s `toString` is the name a page's `.content` gives it.
- Added `PushException.TwoNames`, for a push of a template whose `.metadata` and definition
  each give it a different new name.
- Added `last` to `SyncProgress.Fetching`, the item just read or skipped.
- Added `sentBytes` and `totalBytes` to `SyncProgress.Sending`, the same progress in bytes.
- Added `onProgress` to `Client.storeBody`, `Document.storeBody`, `EntryFile.store` and
  `RawClient.download`, which hears a `DownloadProgress`, the bytes received of the file's
  size, as a pdf or epub arrives, and once at its whole size for any other file or one the
  store holds. Cancelling any of them stops the download where it is, storing nothing.
  `Platform.download` takes a callback for the bytes that have arrived, which
  `OkHttpPlatform` calls as the body streams in, and stops its request when cancelled.
