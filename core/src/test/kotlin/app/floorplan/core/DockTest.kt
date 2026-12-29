package app.floorplan.core

import kotlin.test.*

class DockTest {
    /** Ten metres square with a wall across it at y = 5000 to 5100. */
    private fun map(dock: Pose, robot: Pose? = null, upright: Boolean = false): FloorMap {
        val cells = ByteArray(200 * 200) { 1 }
        for (i in 0 until 200) for (w in 100..101) cells[if (upright) i * 200 + w else w * 200 + i] = 2
        return FloorMap("1", emptyList(), Raster(200, 200, 0f, 0f, 50f, cells), emptyList(), emptyList(), dock, robot, emptyList())
    }

    @Test fun facesAwayFromTheWallItStandsAgainst() {
        assertEquals(90f, map(Pose(3000f, 5300f, 0f)).dockFacing())
        assertEquals(270f, map(Pose(3000f, 4800f, 0f)).dockFacing())
        assertEquals(0f, map(Pose(5300f, 3000f, 90f), upright = true).dockFacing())
        assertEquals(180f, map(Pose(4800f, 3000f, 90f), upright = true).dockFacing())
    }

    @Test fun aRobotReportedBeyondTheWallDoesNotTurnTheDock() =
        assertEquals(270f, map(Pose(3000f, 4800f, 0f), Pose(3000f, 5300f, 90f)).dockFacing())

    @Test fun knowsWhenItIsOnTheDock() {
        for (a in listOf(Activity.Charging, Activity.Docked, Activity.DryingMop, Activity.Emptying)) assertTrue(RobotState(activity = a).onDock, "$a")
        for (a in listOf(Activity.Cleaning, Activity.Paused, Activity.Returning, Activity.Idle, null)) assertFalse(RobotState(activity = a, charging = true).onDock, "$a")
    }
}
