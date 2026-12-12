package com.tanner.logwatcher;

import org.junit.Test;
import static org.junit.Assert.*;

public class LogHistoryTest {
    @Test public void foldsAndRestoresFramesWithSourceAndSeverityFiltering() {
        var history = new LogHistory();
        history.append("[b.log] INFO boot\n[a.log] ERROR IllegalStateException\n[b.log] WARN other\n[a.log]   at demo.Foo.run(Foo.java:17)\n");
        history.setLevel("ERROR");
        history.setSource("a.log");
        assertTrue(history.replay().contains("Foo.java:17"));
        history.setFold(true);
        assertEquals("[a.log] ERROR IllegalStateException\n", history.replay());
        assertTrue(history.latestException().contains("Foo.java:17"));
        assertFalse(history.latestException().contains("other"));
        history.setKeyword("unknown");
        assertEquals("", history.replay());
        history.clear();
        assertEquals("", history.latestException());
    }
}
