package io.github.dcc5480.dragonbackup.core.edit;

/**
 * How far an edit of a store (delete, rewrite) has got, stage by stage, for a progress
 * meter: each stage names its work as a number of items, or as bytes (compacting).
 */
public interface EditProgress {
    EditProgress NONE = new EditProgress() {
        @Override
        public void stage(String name, long items, long bytes) {
        }

        @Override
        public void items(long n) {
        }

        @Override
        public void bytesDone(long bytes) {
        }
    };

    /** A new stage begins, with this much work: items, or (items 0) bytes. */
    void stage(String name, long items, long bytes);

    /** n more of the stage's items are done (any thread). */
    void items(long n);

    /** The stage's bytes done so far. */
    void bytesDone(long bytes);
}
