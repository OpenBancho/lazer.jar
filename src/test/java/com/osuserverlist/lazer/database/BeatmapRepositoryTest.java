package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.models.BeatmapRecord;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BeatmapRepositoryTest {

    @Test
    void invalidateEvictsCachedBeatmapByMd5AndSetId() {
        DatabaseManager stubDb = new DatabaseManager(null) {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                throw new java.sql.SQLException("offline");
            }
        };
        BeatmapRepository repo = new BeatmapRepository(stubDb);

        BeatmapRecord bm1 = new BeatmapRecord();
        bm1.id = 101;
        bm1.setId = 10;
        bm1.md5 = "md5_one";
        repo.putCache(bm1);

        assertSame(bm1, repo.findBeatmapById(101));
        assertSame(bm1, repo.findBeatmapByMd5("md5_one"));

        repo.invalidate("md5_one", 0);
        // After invalidation, cache miss falls through to offline stub DB -> returns null
        assertNull(repo.findBeatmapById(101));
        assertNull(repo.findBeatmapByMd5("md5_one"));

        BeatmapRecord bm2 = new BeatmapRecord();
        bm2.id = 202;
        bm2.setId = 20;
        bm2.md5 = "md5_two";
        repo.putCache(bm2);
        assertSame(bm2, repo.findBeatmapById(202));

        repo.invalidate("", 20);
        assertNull(repo.findBeatmapById(202));
        assertNull(repo.findBeatmapByMd5("md5_two"));
    }
}
