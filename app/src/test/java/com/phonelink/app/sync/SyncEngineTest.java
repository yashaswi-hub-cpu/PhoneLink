package com.phonelink.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.util.Random;

import static com.phonelink.app.sync.Rig.T0;
import static com.phonelink.app.sync.Rig.read;
import static com.phonelink.app.sync.Rig.rp;
import static com.phonelink.app.sync.Rig.write;

public class SyncEngineTest {
    private Rig r;

    @Before public void setUp() throws Exception {
        r = new Rig();
    }

    @After public void tearDown() {
        r.close();
    }

    private static boolean has(java.util.List<SyncEngine.Pending> l, String kind, String path) {
        for (SyncEngine.Pending p : l) if (p.kind.equals(kind) && p.path.equals(path)) return true;
        return false;
    }

    // ---------------- selective sync ----------------
    @Test public void onlySelectedFilesAndFoldersAreSynced() throws Exception {
        write(r.h("DCIM/a.txt"), "A", T0);
        write(r.h("DCIM/b.txt"), "B", T0);
        write(r.h("Music/c.txt"), "C", T0);
        write(r.h("Docs/d.txt"), "D", T0);
        r.select("DCIM/a.txt", false);
        r.select("Music", true);
        SyncEngine.Result res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertEquals("A", read(r.l("DCIM/a.txt")));
        assertEquals("C", read(r.l("Music/c.txt")));
        assertFalse(r.l("DCIM/b.txt").exists());
        assertFalse(r.l("Docs").exists());

        // unselected files stay completely outside, in both directions
        write(r.h("DCIM/new.txt"), "N", T0);
        write(r.h("Docs/e.txt"), "E", T0);
        write(r.l("DCIM/localonly.txt"), "L", T0);
        write(r.h("Music/later.txt"), "M", T0);
        res = r.sync();
        assertTrue(res.errors.isEmpty());
        assertFalse(r.l("DCIM/new.txt").exists());
        assertFalse(r.l("Docs/e.txt").exists());
        assertFalse(r.h("DCIM/localonly.txt").exists());
        assertEquals("M", read(r.l("Music/later.txt")));
        assertEquals(2, r.state().sels.size());
        assertFalse(r.state().base.containsKey(rp("DCIM/b.txt")));
    }

    @Test public void selectingAFolderDropsNarrowerSelectionsAndIgnoresCoveredOnes() throws Exception {
        SyncState st = new SyncState();
        assertTrue(st.addSelection(new Sel(rp("Music/x.mp3"), false)));
        assertTrue(st.addSelection(new Sel(rp("Music"), true)));
        assertEquals(1, st.sels.size());
        assertFalse(st.addSelection(new Sel(rp("Music/y.mp3"), false)));
        assertEquals(1, st.sels.size());
    }

    // ---------------- change detection ----------------
    @Test public void newModifiedChangesFlowBothWays() throws Exception {
        write(r.h("Docs/a.txt"), "one", T0);
        r.select("Docs", true);
        r.sync();
        assertEquals("one", read(r.l("Docs/a.txt")));

        write(r.l("Docs/a.txt"), "two-from-local", T0 + 5000);       // modified here
        write(r.l("Docs/made-here.txt"), "new-local", T0 + 5000);      // new here
        write(r.h("Docs/made-there.txt"), "new-remote", T0 + 6000);    // new there
        SyncEngine.Result res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertEquals(2, res.up);
        assertEquals(1, res.down);
        assertEquals("two-from-local", read(r.h("Docs/a.txt")));
        assertEquals("new-local", read(r.h("Docs/made-here.txt")));
        assertEquals("new-remote", read(r.l("Docs/made-there.txt")));
        // the replaced version was kept on the other phone
        assertTrue(r.hostTrash().toString(), r.hostTrash().contains("Docs/a.txt"));

        write(r.h("Docs/a.txt"), "three-from-remote", T0 + 9000);     // modified there
        res = r.sync();
        assertEquals(1, res.down);
        assertEquals("three-from-remote", read(r.l("Docs/a.txt")));
        assertTrue(r.localTrash().toString(), r.localTrash().contains(rp("Docs/a.txt")));
    }

    @Test public void zeroByteFilesSync() throws Exception {
        write(r.h("Docs/empty.txt"), "", T0);
        r.select("Docs", true);
        r.sync();
        assertTrue(r.l("Docs/empty.txt").isFile());
        write(r.l("Docs/empty2.txt"), "", T0);
        SyncEngine.Result res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertTrue(r.h("Docs/empty2.txt").isFile());
    }

    @Test public void renamesAreMovedNotResent() throws Exception {
        write(r.h("Docs/big.bin"), "0123456789", T0);
        write(r.h("Docs/other.bin"), "abc", T0);
        r.select("Docs", true);
        r.sync();
        int puts = r.remote.puts, reads = r.remote.reads;

        assertTrue(r.l("Docs/big.bin").renameTo(r.l("Docs/renamed-here.bin")));   // renamed on this phone
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.moved);
        assertTrue(r.h("Docs/renamed-here.bin").isFile());
        assertFalse(r.h("Docs/big.bin").exists());
        assertEquals(puts, r.remote.puts);
        assertEquals(reads, r.remote.reads);

        assertTrue(r.h("Docs/other.bin").renameTo(r.h("Docs/renamed-there.bin")));   // renamed on the other phone
        res = r.sync();
        assertEquals(1, res.moved);
        assertTrue(r.l("Docs/renamed-there.bin").isFile());
        assertFalse(r.l("Docs/other.bin").exists());
        assertEquals(puts, r.remote.puts);
        assertEquals(reads, r.remote.reads);
        assertEquals(2, r.state().base.size());
    }

    // ---------------- deletions are recoverable ----------------
    @Test public void deletionsGoToTrashOnTheOtherSide() throws Exception {
        write(r.h("Docs/x.txt"), "X", T0);
        write(r.h("Docs/y.txt"), "Y", T0);
        r.select("Docs", true);
        r.sync();
        assertTrue(r.l("Docs/x.txt").delete());           // deleted here
        assertTrue(r.h("Docs/y.txt").delete());           // deleted there
        SyncEngine.Result res = r.sync();
        assertEquals(2, res.trashed);
        assertFalse(r.h("Docs/x.txt").exists());
        assertFalse(r.l("Docs/y.txt").exists());
        assertTrue(r.hostTrash().toString(), r.hostTrash().contains("Docs/x.txt"));
        assertTrue(r.localTrash().toString(), r.localTrash().contains(rp("Docs/y.txt")));
        assertEquals("X", read(findIn(new File(r.host, LocalFs.TRASH), "x.txt")));
        assertEquals("Y", read(findIn(new File(r.localBase, LocalFs.TRASH), "y.txt")));
    }

    private static File findIn(File dir, String name) {
        File[] k = dir.listFiles();
        if (k != null) for (File f : k) {
            if (f.isFile() && f.getName().equals(name)) return f;
            if (f.isDirectory()) {
                File x = findIn(f, name);
                if (x != null) return x;
            }
        }
        return null;
    }

    @Test public void bigDeleteBatchIsHeldUntilApproved() throws Exception {
        for (int i = 0; i < 20; i++) write(r.h("Pics/p" + i + ".jpg"), "img" + i, T0);
        r.select("Pics", true);
        r.sync();
        for (int i = 0; i < 20; i++) assertTrue(r.l("Pics/p" + i + ".jpg").delete());
        SyncEngine.Result res = r.sync();
        assertEquals(20, res.held.size());
        assertEquals(0, res.trashed);
        for (int i = 0; i < 20; i++) assertTrue(r.h("Pics/p" + i + ".jpg").isFile());
        assertEquals(20, r.state().held.size());
        assertTrue(has(r.pending(), "deleted", rp("Pics/p3.jpg")));

        res = r.sync(true);   // user approves
        assertEquals(20, res.trashed);
        assertFalse(r.h("Pics/p3.jpg").exists());
        assertEquals(20, r.hostTrash().size());
    }

    @Test public void missingLocalFolderIsAnErrorNotADeletion() throws Exception {
        write(r.h("Docs/a.txt"), "A", T0);
        write(r.h("Docs/b.txt"), "B", T0);
        r.select("Docs", true);
        r.sync();
        LocalFs.deleteTree(r.l("Docs"));   // like an unmounted SD card or revoked storage access
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.errors.size());
        assertEquals(0, res.trashed);
        assertTrue(r.h("Docs/a.txt").isFile());
        assertTrue(r.h("Docs/b.txt").isFile());
        assertTrue(has(r.pending(), "error", rp("Docs") + ": Local folder is missing"));
    }

    @Test public void unavailableStorageOnTheOtherPhoneIsAnErrorNotADeletion() throws Exception {
        write(new File(r.localBase, "SD card/Videos/v.mp4"), "V", T0);   // pretend an earlier sync from an SD card
        SyncState st = r.state();
        st.addSelection(new Sel("SD card/Videos", true));
        st.base.put("SD card/Videos/v.mp4", new SyncState.Base(new Meta(1, T0), new Meta(1, T0)));
        st.save(r.stateFile);
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.errors.size());
        assertEquals(0, res.trashed);
        assertEquals("V", read(new File(r.localBase, "SD card/Videos/v.mp4")));
    }

    @Test public void lostStateFileNeverDeletesAnything() throws Exception {
        write(r.h("Docs/a.txt"), "A", T0);
        write(r.l("Docs/b.txt"), "B", T0);
        r.select("Docs", true);
        r.sync();
        SyncState st = r.state();
        st.base.clear();           // state damaged / lost
        st.save(r.stateFile);
        SyncEngine.Result res = r.sync();
        assertEquals(0, res.trashed);
        assertEquals(0, res.conflicts.size());
        assertEquals("A", read(r.h("Docs/a.txt")));
        assertEquals("B", read(r.h("Docs/b.txt")));
        assertEquals(2, r.state().base.size());
    }

    // ---------------- conflicts ----------------
    @Test public void editsOnBothPhonesKeepBothCopiesOnBoth() throws Exception {
        write(r.h("Docs/a.txt"), "base", T0);
        r.select("Docs", true);
        r.sync();
        write(r.l("Docs/a.txt"), "local-edit", T0 + 10_000);
        write(r.h("Docs/a.txt"), "remote-edit", T0 + 20_000);   // remote is newer
        SyncEngine.Result res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertEquals(1, res.conflicts.size());
        String c = res.conflicts.get(0).substring(res.conflicts.get(0).lastIndexOf('/') + 1);
        assertTrue(c, c.startsWith("a.sync-conflict-") && c.endsWith(".txt"));
        // newer one keeps the name; the other is kept next to it; both phones have both
        assertEquals("remote-edit", read(r.l("Docs/a.txt")));
        assertEquals("remote-edit", read(r.h("Docs/a.txt")));
        assertEquals("local-edit", read(r.l("Docs/" + c)));
        assertEquals("local-edit", read(r.h("Docs/" + c)));
        assertEquals(1, r.state().conflicts.size());   // listed for the user until cleared
        res = r.sync();                                  // and it stays quiet afterwards
        assertEquals(0, res.conflicts.size());
        assertEquals(0, res.up + res.down);
    }

    @Test public void conflictWhenLocalIsNewer() throws Exception {
        write(r.h("Docs/a.txt"), "base", T0);
        r.select("Docs", true);
        r.sync();
        write(r.l("Docs/a.txt"), "local-edit", T0 + 30_000);    // local is newer
        write(r.h("Docs/a.txt"), "remote-edit", T0 + 20_000);
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.conflicts.size());
        String c = res.conflicts.get(0).substring(res.conflicts.get(0).lastIndexOf('/') + 1);
        assertEquals("local-edit", read(r.h("Docs/a.txt")));
        assertEquals("local-edit", read(r.l("Docs/a.txt")));
        assertEquals("remote-edit", read(r.h("Docs/" + c)));
        assertEquals("remote-edit", read(r.l("Docs/" + c)));
    }

    @Test public void sameEditOnBothPhonesIsNotAConflict() throws Exception {
        write(r.h("Docs/a.txt"), "base", T0);
        r.select("Docs", true);
        r.sync();
        write(r.l("Docs/a.txt"), "same", T0 + 10_000);
        write(r.h("Docs/a.txt"), "same", T0 + 20_000);
        SyncEngine.Result res = r.sync();
        assertEquals(0, res.conflicts.size());
        assertEquals(1, res.adopted);
    }

    @Test public void deletedHereButChangedThereComesBack() throws Exception {
        write(r.h("Docs/a.txt"), "base", T0);
        r.select("Docs", true);
        r.sync();
        assertTrue(r.l("Docs/a.txt").delete());
        write(r.h("Docs/a.txt"), "changed-there", T0 + 20_000);
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.down);
        assertEquals(0, res.trashed);
        assertEquals("changed-there", read(r.l("Docs/a.txt")));
        assertEquals("changed-there", read(r.h("Docs/a.txt")));
    }

    @Test public void changedHereButDeletedThereGoesBack() throws Exception {
        write(r.h("Docs/a.txt"), "base", T0);
        r.select("Docs", true);
        r.sync();
        write(r.l("Docs/a.txt"), "changed-here", T0 + 20_000);
        assertTrue(r.h("Docs/a.txt").delete());
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.up);
        assertEquals("changed-here", read(r.h("Docs/a.txt")));
    }

    // ---------------- offline queue ----------------
    @Test public void offlineChangesAreQueuedAndSentWhenTheLinkReturns() throws Exception {
        write(r.h("Docs/keep.txt"), "keep", T0);
        write(r.h("Docs/edit.txt"), "old", T0);
        write(r.h("Docs/gone.txt"), "gone", T0);
        r.select("Docs", true);
        assertTrue(r.sync().errors.isEmpty());
        long okBefore = r.state().lastOk;
        assertTrue(okBefore > 0);

        r.srv.down = true;   // other phone unreachable
        write(r.l("Docs/edit.txt"), "new-content!", T0 + 10_000);
        write(r.l("Docs/fresh.txt"), "fresh", T0 + 10_000);
        assertTrue(r.l("Docs/gone.txt").delete());

        SyncEngine.Result res = r.sync();
        assertTrue(res.offline);
        assertEquals(0, res.up + res.down + res.trashed);
        assertEquals(okBefore, r.state().lastOk);                      // "last successful sync" is not touched
        assertTrue(r.state().lastNote.contains("not reachable"));
        // the queue is visible with no connection at all
        assertTrue(has(r.pending(), "modified", rp("Docs/edit.txt")));
        assertTrue(has(r.pending(), "new", rp("Docs/fresh.txt")));
        assertTrue(has(r.pending(), "deleted", rp("Docs/gone.txt")));
        assertEquals("old", read(r.h("Docs/edit.txt")));                // nothing reached the other phone
        assertEquals("keep", read(r.l("Docs/keep.txt")));              // local files still there and readable

        r.srv.down = false;   // link returns
        res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertFalse(res.offline);
        assertEquals("new-content!", read(r.h("Docs/edit.txt")));
        assertEquals("fresh", read(r.h("Docs/fresh.txt")));
        assertFalse(r.h("Docs/gone.txt").exists());
        assertTrue(r.hostTrash().contains("Docs/gone.txt"));
        assertTrue(r.state().lastOk > okBefore || r.state().lastOk >= okBefore);
        assertEquals("", r.state().lastNote);
        assertTrue(r.pending().isEmpty());
    }

    @Test public void linkLostInTheMiddleStopsCleanlyAndContinuesLater() throws Exception {
        for (int i = 0; i < 4; i++) write(r.l("Docs/f" + i + ".txt"), "data" + i, T0);
        r.select("Docs", true);
        // first sync: remote folder does not exist yet -> error, nothing lost
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.errors.size());
        r.h("Docs").mkdirs();
        r.remote.cutPut = 2;   // drop the link during the first upload
        res = r.sync();
        assertFalse(res.errors.isEmpty());
        res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        for (int i = 0; i < 4; i++) assertEquals("data" + i, read(r.h("Docs/f" + i + ".txt")));
    }

    // ---------------- resumable transfers ----------------
    private static byte[] blob(int n) {
        byte[] b = new byte[n];
        new Random(42).nextBytes(b);
        return b;
    }

    @Test public void interruptedDownloadResumesFromWhereItStopped() throws Exception {
        byte[] data = blob(3_000_000);
        Rig.writeBytes(r.h("Videos/clip.bin"), data, T0);
        r.select("Videos", true);
        r.remote.cutRead = 1_200_000;
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.errors.size());
        assertFalse(r.l("Videos/clip.bin").exists());              // no half file under the real name
        File part = new LocalFs(r.localBase).partFile(rp("Videos/clip.bin"), new Meta(3_000_000, T0));
        assertEquals(1_200_000, part.length());

        res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertEquals(1_200_000, r.remote.lastReadOffset);           // asked only for the rest
        assertEquals(Util.sha256(r.h("Videos/clip.bin")), Util.sha256(r.l("Videos/clip.bin")));
        assertFalse(part.exists());
    }

    @Test public void interruptedUploadResumesAndIsInvisibleUntilComplete() throws Exception {
        byte[] data = blob(3_000_000);
        r.h("Videos").mkdirs();
        r.select("Videos", true);
        Rig.writeBytes(r.l("Videos/clip.bin"), data, T0);
        r.remote.cutPut = 1_000_000;
        SyncEngine.Result res = r.sync();
        assertEquals(1, res.errors.size());
        assertFalse(r.h("Videos/clip.bin").exists());               // not visible half-sent
        res = r.sync();
        assertTrue(res.errors.toString(), res.errors.isEmpty());
        assertEquals(1_000_000, r.remote.lastPutOffset);            // continued, not restarted
        assertEquals(Util.sha256(r.l("Videos/clip.bin")), Util.sha256(r.h("Videos/clip.bin")));
        File[] left = r.h("Videos").listFiles();
        assertEquals(1, left.length);                                // staging file gone
    }

    // ---------------- state file ----------------
    @Test public void stateSurvivesOddNamesAndRestart() throws Exception {
        SyncState st = new SyncState();
        st.localBase = "/x/y z";
        st.addSelection(new Sel("Internal storage/Wei\u00dfe Datei\tmit tab", false));
        String odd = "Internal storage/a\nb/\u00e9\u4e2d.txt";
        st.base.put(odd, new SyncState.Base(new Meta(1, 2), new Meta(3, 4)));
        st.errors.put(odd, "bad\tthing\nhappened");
        st.conflicts.add(odd);
        st.lastOk = 5;
        st.lastTry = 6;
        st.lastNote = "note\twith tab";
        st.save(r.stateFile);
        SyncState b = SyncState.load(r.stateFile);
        assertEquals("/x/y z", b.localBase);
        assertEquals("Internal storage/Wei\u00dfe Datei\tmit tab", b.sels.get(0).rel);
        assertEquals(3, b.base.get(odd).remote.size);
        assertEquals("bad\tthing\nhappened", b.errors.get(odd));
        assertEquals(odd, b.conflicts.get(0));
        assertEquals(5, b.lastOk);
        assertEquals("note\twith tab", b.lastNote);
    }

    @Test public void stopSyncingKeepsLocalCopyAndForgetsState() throws Exception {
        write(r.h("Docs/a.txt"), "A", T0);
        r.select("Docs", true);
        r.sync();
        SyncState st = r.state();
        st.removeSelection(rp("Docs"));
        st.save(r.stateFile);
        assertTrue(r.l("Docs/a.txt").isFile());
        assertTrue(r.state().base.isEmpty());
        assertTrue(r.state().sels.isEmpty());
        assertTrue(r.h("Docs/a.txt").delete());
        r.sync();
        assertTrue(r.l("Docs/a.txt").isFile());   // no longer part of sync, so untouched
    }
}
