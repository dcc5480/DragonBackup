package io.github.dcc5480.dragonbackup;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a singleplayer restore shows between leaving the world and opening it again (mod-common SingleplayerRestoreFlow). */
class SingleplayerRestoreFlowTest {
    @Test
    void theRestoreScreenStaysUntilTheSwapThenTheWorldReopens() {
        SingleplayerRestoreFlow.requestLeave("World", true);
        assertTrue(SingleplayerRestoreFlow.takeLeaveRequest());
        assertEquals(SingleplayerRestoreFlow.RESTORING, SingleplayerRestoreFlow.screenText(true));
        assertNull(SingleplayerRestoreFlow.screenText(false), "shown already");
        assertEquals(SingleplayerRestoreFlow.RESTORING, SingleplayerRestoreFlow.screenText(true), "the title screen is replaced");
        assertNull(SingleplayerRestoreFlow.takeWorldToReopen(), "the swap is still running");
        assertTrue(SingleplayerRestoreFlow.waiting());

        SingleplayerRestoreFlow.closing(BackupProcess.CLOSING_TO_FINISH);
        assertEquals(BackupProcess.CLOSING_TO_FINISH, SingleplayerRestoreFlow.screenText(false));

        SingleplayerRestoreFlow.swapFinished(true);
        assertEquals("World", SingleplayerRestoreFlow.takeWorldToReopen());
        assertFalse(SingleplayerRestoreFlow.waiting());
        assertNull(SingleplayerRestoreFlow.takeWorldToReopen());
    }

    @Test
    void aFailedSwapIsShownBeforeTheTitleScreen() {
        SingleplayerRestoreFlow.requestLeave("World", true);
        SingleplayerRestoreFlow.takeLeaveRequest();
        SingleplayerRestoreFlow.screenText(true);
        SingleplayerRestoreFlow.swapFinished(false);
        assertEquals(SingleplayerRestoreFlow.FAILED, SingleplayerRestoreFlow.screenText(false));
        assertNull(SingleplayerRestoreFlow.takeWorldToReopen());
        assertTrue(SingleplayerRestoreFlow.waiting(), "the failure stays on the screen a while");
    }

    @Test
    void everyScreenTextFitsOneLineOfTheDefaultWindow() {
        // The game's message screen draws one line, cut off at the window's edges; the default
        // window (854 wide, GUI scale 2) has room for about 70 characters.
        for (String text : new String[] {SingleplayerRestoreFlow.RESTORING, SingleplayerRestoreFlow.FAILED,
                BackupProcess.CLOSING_TO_FINISH, BackupProcess.CLOSE_TO_FINISH}) {
            assertTrue(text.length() <= 55, text);
        }
    }

    @Test
    void withoutReopeningTheTitleScreenComesBackAfterTheSwap() {
        SingleplayerRestoreFlow.requestLeave("World", false);
        SingleplayerRestoreFlow.takeLeaveRequest();
        SingleplayerRestoreFlow.swapFinished(true);
        assertNull(SingleplayerRestoreFlow.takeWorldToReopen());
        assertFalse(SingleplayerRestoreFlow.waiting());
    }
}
