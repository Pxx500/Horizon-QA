package com.gtnewhorizons.horizonqa.client;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

public class ClientSessionTest {

    @Test
    public void cancelledHoldNeverPressesItsKey() {
        ClientSession session = new ClientSession(new File("unused"), ignored -> {});
        boolean[] resolved = { false };
        session.hold(settings -> {
            resolved[0] = true;
            return null;
        }, 5)
            .cancel(false);
        // Without the guard this reaches Minecraft, which does not exist here
        session.operations()
            .dispatch(ClientTaskQueue.Phase.START);
        assertTrue(
            session.operations()
                .isIdle());
        assertFalse(resolved[0]);
    }

    @Test
    public void holdReassertsOnlyWhileNoScreenHasOpened() {
        ClientSession.HoldProgress progress = new ClientSession.HoldProgress(5);
        int[] reasserts = { 0 };
        Runnable reassert = () -> reasserts[0]++;

        assertFalse(progress.advance(false, reassert));
        assertEquals(1, reasserts[0]);

        // Opening a screen releases held keys in vanilla and must stop reassertion
        assertFalse(progress.advance(true, reassert));
        assertEquals(1, reasserts[0]);

        // Even if the screen closes later, the interrupted hold does not re-press
        assertFalse(progress.advance(false, reassert));
        assertEquals(1, reasserts[0]);

        assertFalse(progress.advance(false, reassert));
        assertEquals(1, reasserts[0]);

        assertTrue(progress.advance(false, reassert));
        assertEquals(1, reasserts[0]);
    }
}
