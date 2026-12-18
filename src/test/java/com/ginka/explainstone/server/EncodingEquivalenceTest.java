package com.ginka.explainstone.server;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertNotNull;

import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import com.ginka.explainstone.logic.DeletedTracks;
import com.ginka.explainstone.logic.History;
import com.ginka.explainstone.media.Codec;
import com.ginka.explainstone.media.TrackCatalog;
import com.ginka.explainstone.media.TrackEntry;
import com.ginka.explainstone.media.TrackId;
import com.ginka.explainstone.media.TrackOwner;

/**
 * 批次 11（附录 G.8 B4）：三份全量快照的流式 {@code encodeTo} 与一次性 {@code encode}
 * 必须写出完全相同的字节（写线程两条路径不能给出两种文件内容）。
 */
public class EncodingEquivalenceTest {

    private static final String HEX_A = "33f2ab75fae29b5853150cd06e1f203cab5e06c4";
    private static final String HEX_B = "447a6e22e731d5418b6e62713949ef70574ceb2a";

    @Test
    public void catalogSnapshotEncodeToMatchesEncode() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertNotNull(id);
        TrackCatalog catalog = new TrackCatalog();
        catalog.add(new TrackEntry(id, "song.ogg", 1234L, 5000L, Codec.OPUS));
        Map<String, Long> mtimes = new HashMap<String, Long>();
        mtimes.put("song.ogg", Long.valueOf(987654321L));
        Map<TrackId, TrackOwner> owners = new HashMap<TrackId, TrackOwner>();
        owners.put(id, TrackOwner.untracked());

        assertSameBytes(CatalogIndex.compacted(catalog, 4, mtimes, owners));
    }

    @Test
    public void historySnapshotEncodeToMatchesEncode() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_A);
        assertNotNull(id);
        History history = new History();
        history.record(id, History.Kind.UPLOADED, "song.ogg", "alice", 1000L);
        history.record(id, History.Kind.DELETED, "song.ogg", "bob", 2000L);

        assertSameBytes(HistoryIndex.compacted(history));
    }

    @Test
    public void deletedSnapshotEncodeToMatchesEncode() throws Exception {
        TrackId id = TrackId.parseOrNull(HEX_B);
        assertNotNull(id);
        DeletedTracks tracks = new DeletedTracks();
        tracks.record(id, "gone.ogg");

        assertSameBytes(DeletedIndex.compacted(tracks));
        assertSameBytes(DeletedIndex.compacted(new DeletedTracks()));
    }

    private static void assertSameBytes(WriteQueue.Snapshot snapshot) throws Exception {
        assertNotNull(snapshot);
        byte[] direct = snapshot.encode();
        ByteArrayOutputStream streamed = new ByteArrayOutputStream();
        snapshot.encodeTo(streamed);
        assertArrayEquals("encodeTo 与 encode 的字节必须一致", direct, streamed.toByteArray());
    }
}
