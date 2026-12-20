package javaasync.eclipse.tests;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import javaasync.eclipse.StoppedInGeneratedSource;
import org.eclipse.debug.core.DebugEvent;
import org.junit.Test;

/** Only a real stop opens the source: the suspend events after an evaluation must not. */
public class StoppedInGeneratedSourceTest {

    @Test
    public void breakpointsAndStepsAreStops() {
        assertTrue(StoppedInGeneratedSource.isRealStop(DebugEvent.BREAKPOINT));
        assertTrue(StoppedInGeneratedSource.isRealStop(DebugEvent.STEP_END));
        assertTrue(StoppedInGeneratedSource.isRealStop(DebugEvent.UNSPECIFIED));
    }

    @Test
    public void evaluationsAndPausesAreNot() {
        assertFalse(StoppedInGeneratedSource.isRealStop(DebugEvent.EVALUATION));
        assertFalse(StoppedInGeneratedSource.isRealStop(DebugEvent.EVALUATION_IMPLICIT));
        assertFalse(StoppedInGeneratedSource.isRealStop(DebugEvent.CLIENT_REQUEST));
    }
}
