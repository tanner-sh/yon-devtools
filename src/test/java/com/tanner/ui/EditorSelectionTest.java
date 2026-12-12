package com.tanner.ui;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

public class EditorSelectionTest extends BasePlatformTestCase {
    public void testSelectedTextActions() {
        for (String id : new String[]{"Dictionary", "Language", "NccAction", "Deployment", "Stack"}) {
            assertNotNull(id, ActionManager.getInstance().getAction("dev.editor." + id));
        }
        assertTrue(EditorSelection.INSTANCE.isTable("bd_psndoc"));
        assertFalse(EditorSelection.INSTANCE.isTable("bd_psndoc where"));
        assertTrue(EditorSelection.INSTANCE.isClass("nc.vo.Example"));
        var frames = EditorSelection.INSTANCE.frames("Exception\n at app/xyz.Order$1.call(Order.java:213)\n"
                + " at xyz.Other.run(Unknown Source)\n at xyz.Other.run(Other.java:0)").iterator();
        var frame = frames.next();
        assertEquals("xyz.Order", frame.getFirst());
        assertEquals(213, frame.getSecond().intValue());
        assertFalse(frames.hasNext());
    }
}
