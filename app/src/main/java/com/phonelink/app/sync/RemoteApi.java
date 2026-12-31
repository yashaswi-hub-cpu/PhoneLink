package com.phonelink.app.sync;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** Everything the sync engine needs from the other phone. Implemented over HTTP by HttpRemote. */
public interface RemoteApi {
    /** 404: the path does not exist. */
    class NotFound extends IOException {
        public NotFound(String m) { super(m); }
    }

    /** 409: the other phone's file is not in the state we expected (changed meanwhile, already exists, ...). */
    class Changed extends IOException {
        public Changed(String m) { super(m); }
    }

    /** 403: not allowed (not a paired phone, outside storage, ...). */
    class Denied extends IOException {
        public Denied(String m) { super(m); }
    }

    boolean ping();

    /** All files under rel (rel itself if it is a file). Key = full relative path. Throws NotFound if rel is missing. */
    Map<String, Meta> tree(String rel) throws IOException;

    /** null if there is no such file. */
    Meta stat(String rel) throws IOException;

    String sha256(String rel) throws IOException;

    /** Bytes of the file from offset to the end. */
    InputStream openRead(String rel, long offset) throws IOException;

    /** How many bytes of this exact upload (size+mtime) the other phone already holds in its staging file. */
    long staged(String rel, long size, long mtime) throws IOException;

    /** Writes len bytes at offset into the staging file. The real file is untouched until commit. */
    void put(String rel, long size, long mtime, long offset, InputStream in, long len) throws IOException;

    /** Moves the staged file into place. expect = what must be there now (null = nothing). Old version goes to the other phone's trash. */
    Meta commit(String rel, long size, long mtime, Meta expect, String sha) throws IOException;

    /** Renames a file. Fails with Changed if the target exists. */
    void move(String from, String to) throws IOException;

    /** Moves a file to the other phone's trash (recoverable). expect must match. */
    void trash(String rel, Meta expect) throws IOException;
}
