# Backup Validation Guide

This document explains how snapshot validation works in the Python backup engine, why it is a very strong confirmation that a snapshot represents the backed-up world, and where the current fast paths reduce validation time without weakening correctness.

## What Validation Proves

Validation answers a very specific question:

> If the snapshot is restored from the backup store, does it reconstruct a world that is equivalent to the source world that was backed up?

For this project, "equivalent" means:

- Region chunks are either byte-identical or semantically identical after Minecraft-specific normalization.
- Non-NBT files are bit-exact.
- NBT files are compared by canonical serialized structure, not by incidental byte layout.
- Removed chunks and removed files are respected according to the snapshot manifest.

That is stronger than just checking that a backup command finished successfully. It verifies that the snapshot manifest, the stored data blobs, diff chains, and restore logic all line up with the source world.

## High-Level Flow

Validation is implemented in `src/mcbackup/validate.py`, centered on `validate_snapshot_v2(...)`.

At a high level it does this:

1. Load the snapshot manifest.
2. Walk every region entry in the manifest.
3. For each region, either take a whole-region fast path or validate chunk-by-chunk.
4. Walk every non-region file in the manifest.
5. For each file, either take a raw-byte fast path or do semantic file validation.
6. Report whether every referenced chunk and file could be reconstructed correctly.

## Chunk Validation

### Normal Path

For each non-removed chunk entry in a region manifest:

1. Read the original chunk blob from the source region file.
2. Reconstruct the stored chunk from the backup store using `_get_chunk_blob_v2(...)`.
   This may require following a diff chain and rebuilding the full chunk blob.
3. Run `validate_chunk(orig_blob, restored_blob)`.

`validate_chunk(...)` uses a layered comparison strategy:

1. Raw blob equality fast path.
   If the compressed chunk blobs are byte-identical, the chunk is immediately valid.
2. Canonical semantic hash comparison.
   If the raw blobs differ, both blobs are hashed with `hash_chunk_canonical(..., use_level2=True)`.
3. Detailed semantic inspection on mismatch.
   If the canonical hashes still differ, validation parses the NBT and compares important semantic content such as:
   - decoded block content by section
   - entity counts
   - tile entity counts

This is why validation is highly reliable even when different palette layouts or other non-semantic encoding differences exist.

### Region Fast Path

Whole-region validation can now short-circuit chunk-by-chunk work when the snapshot manifest contains:

- `_file_hash`
- `_file_size`

If the current source region file has the same size and the same full-file hash as the manifest metadata, validation marks the entire region as valid without restoring each chunk individually.

This is safe because:

- The manifest metadata was recorded from the source region file during backup.
- If the source region file still hashes identically, the exact region file content that produced the snapshot is present.
- Therefore every chunk represented by that region entry is already known to match the source.

This fast path does not weaken validation. It is effectively a stronger byte-level proof for the entire region.

## File Validation

Validation treats files in two categories.

### Binary Files

Binary files are validated with bit-exact comparison.

If the stored bytes differ from the original bytes, validation reports:

- size mismatch, or
- the first differing byte offset

### NBT Files

NBT files are validated semantically.

The validator first determines whether the file should be treated as NBT by checking both:

- the file extension
- whether the content actually looks like NBT

For NBT files the comparison is:

1. Raw byte equality fast path.
   If the original bytes and stored bytes are identical, the file is immediately valid.
2. Parse both sides as NBT.
3. Serialize both into canonical form with `serialize_nbt_canonical(...)`.
4. Compare canonical hashes.
5. If needed, produce a bounded structural diff for diagnostics.

This avoids false failures caused by equivalent NBT with different binary layout.

## Why Validation Is Slower Than Backup

Validation and backup sound similar at first glance, but the work is very different.

### Backup Does Less Work On Unchanged Data

Modern backup performance is dominated by fast reuse paths:

- Whole-region reuse when the region file hash and size match the previous snapshot.
- File reuse when file content matches the previous stored version.
- Diff generation only for changed chunks or changed NBT files.

That means a mostly unchanged world can back up very quickly.

### Validation Still Has To Confirm The Snapshot

Validation is not building a new snapshot. It is proving that an existing snapshot can reconstruct the world. That requires:

- reading the source world again
- reconstructing stored chunks or files from the backup store
- comparing restored data to source data
- performing semantic canonicalization when raw bytes differ

Even with the new region fast path and raw file fast paths, validation is still often slower than backup because it reconstructs and compares existing data rather than just deciding whether to reuse prior references.

### Why Restore Can Also Be Slower Than Backup

Restore has to actually materialize every referenced chunk and file into a destination tree. Backup can skip large unchanged areas by reusing prior manifest references. Restore cannot.

That makes this ordering plausible on large worlds with high unchanged ratios:

- backup fastest
- restore slower
- validation slowest

## Why The Result Is Trustworthy

Validation is trustworthy because it verifies the entire chain, not just one layer.

It checks:

- the manifest points at the right stored versions
- the store can return those versions
- diff chains can be resolved into full blobs or files
- the reconstructed result matches the original source world
- semantic equivalence is preserved even when byte layout differs

A successful validation therefore means all of the following worked together correctly:

- snapshot manifest generation
- chunk/file storage
- diff serialization
- diff reconstruction
- restore logic
- semantic normalization and comparison

In practical terms, if validation passes, the snapshot is an extremely strong representation of the source world at backup time.

## What Fast Paths Do Not Skip

The current fast paths deliberately do not claim more than they can prove.

### Region Fast Path Does Skip Per-Chunk Semantic Checks

That is acceptable because identical full-region bytes are stronger evidence than per-chunk semantic equivalence. If the whole region file matches exactly, each chunk inside it necessarily matches the source file content.

### Validation Still Does Semantic Chunk Comparison When Needed

If the region fast path does not apply, the validator still restores individual chunks and compares semantic canonical hashes.

### Validation Still Does Semantic NBT Comparison When Needed

If an NBT file is not byte-identical, validation still parses and compares canonical structure instead of trusting raw bytes alone.

## Current Limitations

A few intentional limitations remain:

- The region fast path is disabled when tag tracking is active, because tag tracking needs chunk-level parsing of the original source.
- Validation does not yet try to infer semantic equivalence from higher-level history knowledge such as "this chunk version was reused from a prior snapshot". It always validates the current source against the current snapshot result.
- Detailed chunk mismatch diagnostics are still much slower than the fast path and are only reached when simpler checks fail.

## Summary

Validation is reliable because it is restore-aware and semantics-aware.

It does not just ask whether data exists in the store. It asks whether the snapshot can reconstruct the source world correctly.

The current fast paths improve performance without weakening that guarantee:

- identical region file -> whole-region validation success
- identical file bytes -> immediate file validation success
- otherwise -> semantic comparison

That makes validation both practical on large worlds and strong enough to trust as confirmation that a backup accurately represents the world that was backed up.
