# Code flows

For developers: how a backup, a restore, the work after a backup, an edit and the checks
run through the mod and the engine, and on which threads. Each diagram is an overview of
the sections it links to, which have the details and the reasons. Under each, "Tests"
names the test files that take its branches ([testing.md](testing.md) says what each
checks; `python3 tools/docs_coverage.py --tests` lists their tests).
`tests/ci/test_code_flows.py` checks that every class, method, field, command, option and
thread a diagram names is in the code, and that each test file named exists.

## Threads across the two processes

The game's process runs the mod; each backup, restore, check and edit starts the engine as
a process of its own (`EmbeddedEngine`). The tables of threads are in
[mod-architecture.md](mod-architecture.md#threads) and
[java-engine.md](java-engine.md#threads).

```mermaid
flowchart LR
    subgraph game["Game process (the mod)"]
        server["Server thread<br>hooks, commands, schedule"]
        task["DragonBackup-BackupTask<br>DragonBackup-RestoreTask<br>(one task at a time)"]
        readers["DragonBackup-OutputReader<br>DragonBackup-EngineStderr"]
        progress["DragonBackup-Progress"]
        after["DragonBackup-AfterBackup"]
    end
    subgraph engine["Engine process (one command)"]
        writer["the command's thread<br>(the single writer)"]
        workers["dragonbackup-worker<br>(--threads)"]
        jars["DragonBackup-JarGroups"]
        validate["dragonbackup-validate"]
    end
    server -- "BackupProcess.startBackup" --> task
    task -- "save, save-off, save-on<br>(ServerPlatform.execute)" --> server
    task -- "mod-backup, restore" --> writer
    writer --> workers
    workers -- "results in a fixed order" --> writer
    writer --> jars
    writer --> validate
    readers -. "engine output" .- task
    progress -. "progress file" .- writer
    task -- "MirrorSyncs.start" --> after
    after -- "recompress-jars, mod-mirror<br>(lowest priority)" --> engine
```

## A backup, in the mod

[The save before a backup](mod-architecture.md#the-save-before-a-backup);
[mod-interface.md](mod-interface.md) for the engine's command line.

```mermaid
sequenceDiagram
    participant S as Server thread
    participant T as DragonBackup-BackupTask
    participant E as Engine: mod-backup
    participant A as DragonBackup-AfterBackup
    S->>T: BackupProcess.startBackup (a command, the schedule)
    Note over T: refused, nothing changed, when the store is unavailable<br>(StoreLocation.unavailable), a world is a linked one<br>(linkedWorldBackupRefusal) or space is short (checkSpace)
    T->>T: advanceTempCopyQueue (old copies deleted)
    T->>S: pauseSavingAndWait: the save, then save-off
    T->>T: createTempWorldCopy (into .temp-copies)
    T->>S: enableWorldSaving: save-on
    T->>E: spawnBackupProcess (from the copy)
    Note over E: the game folder store, then the world store,<br>then the check of each, then the copy indexes
    E-->>T: exit code and notify file (waitForBackupProcess)
    T->>S: handleBackupResult: 0 told in chat, 2 the check failed, 1 why
    T->>A: MirrorSyncs.start (after a success)
    A->>A: recompress-jars, then mod-mirror
```

A copy that fails resumes saving and reports why; a cancel (`/dragonbackup cancel`) ends
the engine and deletes the copy (`finishCancelled`).

Tests: `test_fabric_server.py`, `test_bukkit_server.py`, `test_commands_singleplayer.py`,
`test_mod_commands.py`.

## A backup, in the engine

[Backing up](java-engine.md#backing-up), [the private section](java-engine.md#the-private-section),
[cut-off backups](java-engine.md#cut-off-backups),
[the check after a backup](java-engine.md#the-check-after-a-backup).

```mermaid
flowchart TD
    start(["mod-backup or backup"]) --> lock["the store's write lock<br>(SnapshotCreator.create)"]
    lock --> settle["a backup cut off before: rolled back,<br>or kept as a partial snapshot (CutOffBackups.settle)"]
    settle --> priv["files the rules mark private: a snapshot<br>of the private section first (backUpPrivateFiles)"]
    priv --> scan["the source listed with the rules (SourceScan)"]
    scan --> regions["region files: workers read, hash and diff<br>each chunk (processRegion)"]
    regions --> files["other files: workers read, hash and diff<br>(processFile), jar entries grouped (JarGroups)"]
    files --> mark["removed paths marked, the rolling read<br>planned (markRollingRead)"]
    mark --> payload["the payload, as a delta of the last when small enough<br>(Manifests.writePayload)"]
    payload --> manifest["the manifest, last (Manifests.writeMain):<br>the snapshot exists from here"]
    manifest --> check{"the check after it<br>(Validator)"}
    check -- "passes" --> index["the copy index written<br>(CopyIndex)"]
    check -- "fails: exit 2" --> readall["the next backup reads every file"]
    index --> notify(["notify file: the result"])
    readall --> notify
```

Branches each file can take: unchanged since the last read (taken over without reading);
unreadable (an entry with `_error` and the reason, the backup goes on); a region file under
4 KiB or damaged (stored as a file); a chunk saved again without changes (its changing
values kept apart, [chunks saved again](java-engine.md#chunks-saved-again-without-changes));
a chunk range backup (only the range read, the rest listed as before).

Tests: `test_end_to_end.py`, `test_cut_off_backups.py`, `test_private_store.py`,
`test_file_times.py`, `test_copy_index.py`, `test_symlinks.py`, `test_resaved_chunks.py`,
`test_chunk_range_backup.py`, `test_manifest_payloads.py`, `test_jar_storage.py`.

## A restore of a world on a server

[Restores](java-engine.md#restores), [restore swaps that are cut short](java-engine.md#restore-swaps-that-are-cut-short),
[singleplayer restores](mod-architecture.md#singleplayer-restores).

```mermaid
sequenceDiagram
    participant S as Server thread
    participant T as DragonBackup-RestoreTask
    participant E as Engine
    T->>T: checks: a linked world, the world folder, space (checkRestoreSpace)
    T->>S: pauseSavingAndWait (saving stays off from here)
    T->>T: createTempWorldCopy
    T->>E: mod-backup: the pre-restore backup of the world as it is
    T->>E: restore, into a session folder (runRestoreProcess):<br>only what differs from the world (KeptFiles)
    T->>T: verifyPreparedRestoreOutput
    T->>T: recordPreparedRestoreState: the state file says "prepared"
    T->>S: requestServerShutdown
    S->>E: on shutdown: complete-restore-swap (applyEngineSwap)
    Note over E: folders renamed, then the unchanged files moved in;<br>each step recorded in the state file: one cut short is undone<br>or finished at the next start (resumeInterruptedSwap)
```

Any step that fails before the state says "prepared" resumes saving, deletes the session
folder and leaves the world as it was. A restore stopped between "prepared" and its first move
is cancelled at the next start (`cancelUnswappedRestore`). A game folder restore
is swapped by a helper process once the game has exited, or a server is done with its files
(`startExternalEnvironmentRestoreHelper`); in singleplayer the swap runs on `DragonBackup-RestoreSwap` while the restore screen shows.

Tests: `test_fabric_server.py`, `test_mod_commands.py`, `test_fabric_singleplayer.py`,
`test_fabric_multiplayer.py`, `test_kept_files.py`.

## The work after a backup

[Jars](java-engine.md#jars), [mirrors](java-engine.md#mirrors).

```mermaid
flowchart TD
    start(["MirrorSyncs.start, on DragonBackup-AfterBackup"]) --> rj["recompress-jars (JarGroups.recompress)"]
    rj --> group{"next group with entries<br>kept as in the jar?"}
    group -- "none, or asked to stop" --> mm
    group -- "yes" --> inflate["each entry decompressed, the deflate level<br>that writes its bytes again found (findLevel)"]
    inflate --> lockj{"the store's write lock free,<br>and the group unchanged?"}
    lockj -- "busy: stop, go on next time" --> mm
    lockj -- "changed meanwhile: skip" --> group
    lockj -- "yes" --> replace["the group replaced in one transaction"] --> group
    mm["mod-mirror (MirrorSync.sync), each mirror"] --> refuse{"the folder is this store's<br>mirror, or empty?"}
    refuse -- "no: refused, reported" --> scheck
    refuse -- "yes" --> rec["an edit cut short: the store's record copied first"]
    rec --> privpart["the private section first, as a store of its own"]
    privpart --> mark{"the store's change_mark<br>as at the last sync?"}
    mark -- "yes" --> newer["only rows numbered above the last highest"]
    mark -- "no (an edit)" --> whole["every row compared: one that fails its check<br>is not copied over the mirror's"]
    newer --> held["snapshots held: only those both hold"]
    whole --> held
    held --> sfiles["snapshot files copied, then old ones removed<br>(none while the store is missing a manifest)"]
    sfiles --> heldall["snapshots held: the store's"]
    heldall --> local["the logs (only the bytes added), failed runs' status files<br>and the copy index; the record removed if the store has none"]
    local --> verify{"--check-every set?<br>(mirrorCheckEvery)"}
    verify -- "yes" --> deep["MirrorCheck.run: an Nth of the pass<br>(RollingCheck.check: rebuilt and checked by hash,<br>versions compared with the store's;<br>compareFiles as a pass starts)"] --> scheck
    verify -- "no" --> scheck{"--check-store-every set?<br>(storeCheckEvery)"}
    refuse -. "no mirrors" .-> scheck
    scheck -- "no" --> done(["each mirror's and store's result in the notify file"])
    scheck -- "yes" --> part["StoreCheck.slice: an Nth of the store's own data<br>(RollingCheck.check)"]
    part --> bad{"damage not known yet, here<br>or found by a mirror's sync?"}
    bad -- "no" --> known{"damage left from before,<br>and mirrors?"}
    known -- "no" --> done
    known -- "yes" --> mend
    bad -- "yes" --> full["StoreCheck.all: everything checked, then what fails once more<br>under the write lock"] --> mend["what a mirror holds soundly put back,<br>each mirror in turn (MirrorSync.repairFrom)"]
    mend --> rest["what is left listed (StoreDamage);<br>read_all_next set, the copy index deleted"] --> done
    done --> told{"damage left?"}
    told -- "yes" --> repair(["an error in chat, and a backup starts<br>(storeDamaged)"])
```

Tests: `test_jar_storage.py`, `test_mirrors.py`, `test_store_check.py`, `test_mirror_singleplayer.py`,
`test_fabric_server.py`.

## Editing a store

[Editing a store](java-engine.md#editing-a-store).

`remove` and `delete`; `rewrite`, the moves between the sections and `apply-private-rules`
share the write lock, the record, the check for missing manifests, the change mark and the
end (`EditFinish`).

```mermaid
flowchart TD
    start(["remove or delete"]) --> lock["the store's write lock"]
    backup(["the next backup, or another edit"]) -- "an edit cut short:<br>UnfinishedEdit.finishLocked" --> lock
    lock --> guard{"a snapshot the store holds whose manifest is missing?<br>(EditGuard, BackupStore.missingSnapshots)"}
    guard -- "yes" --> refuse(["refused: nothing changed"])
    guard -- "no" --> record["the edit recorded in private/unfinished-edit.json<br>(UnfinishedEdit.begin)"]
    record --> read["what every snapshot that stays names (Collector)"]
    read --> manifests["the manifests first: delete removes its snapshots',<br>remove names new payloads in each, then payloads<br>no manifest names go (PayloadEdits)"]
    manifests --> rows["each chunk and file in one transaction: versions<br>no snapshot names deleted, or kept as placeholders,<br>the first with a new change_mark (BackupStore.markChanged),<br>so mirrors compare every row next time"]
    rows --> finish["EditFinish: payloads no manifest names deleted,<br>deleted bytes overwritten, free pages given back"]
    finish --> compact{"--no-compact, or not enough space?"}
    compact -- "no" --> vacuum["VACUUM INTO a new file, which replaces the store"]
    compact -- "yes" --> done(["done"])
    vacuum --> done
    done --> unrecord["the record deleted (UnfinishedEdit.end),<br>once the private section is done too"]
    unrecord --> mirrors{"--dry-run or --no-mirror?"}
    mirrors -- "no" --> sync(["each --mirror DIR, and each existing mirror the game's<br>settings list (GameMirrors), synced (MirrorSync.sync)"])
    mirrors -- "yes" --> left(["mirrors left to the next backup"])
```

Cut short anywhere, the store is consistent and every snapshot it lists restores; running
the same command again finishes the job (`delete` takes the numbers already gone as such a
run, `deleteSelection`), and so does the next backup or edit, from the record (with
`rewrite --random`'s seed, so the same replacements). A `rewrite` stores its rows in one
transaction per section, recording what changed just before the commit.

Tests: `test_store_editing.py`, `test_private_store.py`, `test_move_sections.py`,
`test_missing_manifests.py`.

## The checks

[How the checks relate](validation.md#how-the-checks-relate).

```mermaid
flowchart LR
    diff["each diff, before it is stored:<br>rebuilt in memory, else stored whole"] --> write["the store"]
    write --> validate["the check after each backup<br>(Validator): read back from the store"]
    write --> verify["verify --deep (Verifier),<br>when asked"]
    write --> daily["mirrors: every chunk and file rebuilt<br>once every 24 syncs, a 24th per sync (mod-mirror)"]
    write --> rolling["the store itself: the same after each backup<br>(StoreCheck), repaired by the next backup"]
```

Tests: `test_end_to_end.py`, `test_chunk_hashes.py`, `test_mirrors.py`, `test_store_check.py`.
