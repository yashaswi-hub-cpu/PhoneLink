package com.phonelink.app.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;
import java.util.Map;

import static com.phonelink.app.sync.Rig.T0;
import static com.phonelink.app.sync.Rig.read;
import static com.phonelink.app.sync.Rig.write;

public class ProtocolTest {
    private Rig r;
    private HttpRemote api;

    @Before public void setUp() throws Exception {
        r = new Rig();
        api = new HttpRemote("127.0.0.1", r.srv.port(), r.srv.token, new HttpRemote.Opener() {
            @Override public URLConnection open(URL u) throws IOException {
                return u.openConnection();
            }
        });
    }

    @After public void tearDown() {
        r.close();
    }

    @Test public void wrongTokenIsDenied() throws Exception {
        HttpRemote bad = new HttpRemote("127.0.0.1", r.srv.port(), "nope", new HttpRemote.Opener() {
            @Override public URLConnection open(URL u) throws IOException {
                return u.openConnection();
            }
        });
        assertFalse(bad.ping());
        try {
            bad.tree(Rig.rp("Docs"));
            fail("should be denied");
        } catch (RemoteApi.Denied expected) {
        }
        assertTrue(api.ping());
    }

    @Test public void pathsCannotLeaveTheStorage() throws Exception {
        write(r.h("Docs/a.txt"), "A", T0);
        write(new java.io.File(r.tmp, "secret.txt"), "S", T0);
        String[] evil = {"Internal storage/../secret.txt", "Internal storage/Docs/../../secret.txt", "../secret.txt",
                "Internal storage/.phonelink-trash/x"};
        for (String p : evil) {
            try {
                api.stat(p);
                fail("must be refused: " + p);
            } catch (RemoteApi.Denied expected) {
            }
        }
        try {
            api.trash("Internal storage", null);   // a storage root can never be changed
            fail();
        } catch (RemoteApi.Denied expected) {
        }
        assertTrue(new java.io.File(r.tmp, "secret.txt").isFile());
    }

    @Test public void missingStorageIsNotReportedAsMissingFile() throws Exception {
        try {
            api.tree("SD card/Videos");
            fail();
        } catch (RemoteApi.NotFound e) {
            fail("unplugged storage must not look like a deleted folder");
        } catch (IOException expected) {
        }
        try {
            api.tree("Internal storage/NoSuchFolder");
            fail();
        } catch (RemoteApi.NotFound expected) {
        }
    }

    @Test public void commitIsRefusedIfTheFileChangedMeanwhile() throws Exception {
        write(r.h("Docs/a.txt"), "original", T0);
        Meta seen = api.stat("Internal storage/Docs/a.txt");
        byte[] mine = "my-version".getBytes("UTF-8");
        String p = "Internal storage/Docs/a.txt";
        api.put(p, mine.length, T0 + 5000, 0, new ByteArrayInputStream(mine), mine.length);
        write(r.h("Docs/a.txt"), "changed-by-someone-else", T0 + 9000);   // changes after we looked
        try {
            api.commit(p, mine.length, T0 + 5000, seen, null);
            fail("must be refused");
        } catch (RemoteApi.Changed expected) {
        }
        assertEquals("changed-by-someone-else", read(r.h("Docs/a.txt")));
        assertTrue(r.hostTrash().isEmpty());
    }

    @Test public void newFileCommitRefusesToReplaceAnExistingOne() throws Exception {
        write(r.h("Docs/a.txt"), "exists", T0);
        byte[] b = "x".getBytes("UTF-8");
        String p = "Internal storage/Docs/a.txt";
        api.put(p, 1, T0, 0, new ByteArrayInputStream(b), 1);
        try {
            api.commit(p, 1, T0, null, null);
            fail();
        } catch (RemoteApi.Changed expected) {
        }
        assertEquals("exists", read(r.h("Docs/a.txt")));
    }

    @Test public void corruptUploadIsRejectedByChecksum() throws Exception {
        byte[] b = "hello world".getBytes("UTF-8");
        String p = "Internal storage/Docs/h.txt";
        api.put(p, b.length, T0, 0, new ByteArrayInputStream(b), b.length);
        try {
            api.commit(p, b.length, T0, null, "0000000000000000000000000000000000000000000000000000000000000000");
            fail();
        } catch (IOException expected) {
        }
        assertFalse(r.h("Docs/h.txt").exists());
    }

    @Test public void putCannotLeaveAGapAndTreeStatMoveWork() throws Exception {
        String p = "Internal storage/Docs/g.txt";
        byte[] b = "0123456789".getBytes("UTF-8");
        try {
            api.put(p, 10, T0, 5, new ByteArrayInputStream(b, 5, 5), 5);
            fail("gap");
        } catch (RemoteApi.Changed expected) {
        }
        api.put(p, 10, T0, 0, new ByteArrayInputStream(b, 0, 5), 5);
        assertEquals(5, api.staged(p, 10, T0));
        api.put(p, 10, T0, 5, new ByteArrayInputStream(b, 5, 5), 5);
        Meta m = api.commit(p, 10, T0, null, null);
        assertEquals(10, m.size);
        assertEquals("0123456789", read(r.h("Docs/g.txt")));
        assertEquals(T0, r.h("Docs/g.txt").lastModified());

        Map<String, Meta> t = api.tree("Internal storage/Docs");
        assertEquals(1, t.size());
        assertEquals(10, t.get(p).size);
        assertNull(api.stat("Internal storage/Docs/none.txt"));

        api.move(p, "Internal storage/Docs/sub/moved.txt");
        assertTrue(r.h("Docs/sub/moved.txt").isFile());
        write(r.h("Docs/sub/other.txt"), "o", T0);
        try {
            api.move("Internal storage/Docs/sub/other.txt", "Internal storage/Docs/sub/moved.txt");
            fail("must not overwrite");
        } catch (RemoteApi.Changed expected) {
        }
        assertEquals("0123456789", read(r.h("Docs/sub/moved.txt")));
    }

    @Test public void readFromOffset() throws Exception {
        write(r.h("Docs/r.txt"), "0123456789", T0);
        try (java.io.InputStream in = api.openRead("Internal storage/Docs/r.txt", 4)) {
            byte[] b = new byte[100];
            int n = in.read(b);
            assertEquals("456789", new String(b, 0, n, "UTF-8"));
        }
        assertEquals(Util.sha256(r.h("Docs/r.txt")), api.sha256("Internal storage/Docs/r.txt"));
    }

    @Test public void onlyLocalNetworksAreServed() {
        assertTrue(NetCheck.isPrivatePeer("/192.168.43.5"));
        assertTrue(NetCheck.isPrivatePeer("10.1.2.3"));
        assertTrue(NetCheck.isPrivatePeer("172.16.0.9"));
        assertTrue(NetCheck.isPrivatePeer("172.31.255.1"));
        assertTrue(NetCheck.isPrivatePeer("100.101.102.103"));        // Tailscale
        assertTrue(NetCheck.isPrivatePeer("fd7a:115c:a1e0::1"));      // Tailscale IPv6
        assertTrue(NetCheck.isPrivatePeer("fe80::1%wlan0"));
        assertTrue(NetCheck.isPrivatePeer("127.0.0.1"));
        assertTrue(NetCheck.isPrivatePeer("::ffff:192.168.1.7"));
        assertFalse(NetCheck.isPrivatePeer("8.8.8.8"));
        assertFalse(NetCheck.isPrivatePeer("172.32.0.1"));
        assertFalse(NetCheck.isPrivatePeer("100.63.0.1"));
        assertFalse(NetCheck.isPrivatePeer("100.128.0.1"));
        assertFalse(NetCheck.isPrivatePeer("2401:4900:1234::1"));     // public IPv6 (mobile carrier)
        assertFalse(NetCheck.isPrivatePeer("example.com"));
        assertFalse(NetCheck.isPrivatePeer(""));
        assertFalse(NetCheck.isPrivatePeer(null));
    }
}
