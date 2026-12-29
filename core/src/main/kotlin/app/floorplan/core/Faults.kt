package app.floorplan.core

// Codes from deebot-client const.py, reworded as what to do.
private val faults = mapOf(
    101 to "Battery is low",
    102 to "Lifted off the floor. Put it back down",
    103 to "A drive wheel isn't working. Check for tangled hair",
    104 to "Clean the drop sensors underneath",
    105 to "Stuck. Move it to open floor",
    106 to "Side brush needs replacing",
    107 to "Filter needs replacing",
    108 to "Side brush is tangled",
    109 to "Main brush is tangled",
    110 to "Dustbin isn't fitted",
    111 to "Front bumper is stuck",
    112 to "The laser turret on top isn't working. Check that nothing blocks it",
    113 to "Main brush needs replacing",
    114 to "Dustbin is full",
    125 to "Water tank isn't working",
    126 to "Water tank isn't fitted",
    128 to "Fit both mop pads",
    129 to "A mop pad is tangled",
    301 to "Clean water tank is empty",
    302 to "Dirty water tank is full",
    303 to "Clean water tank isn't fitted",
    304 to "Dirty water tank isn't fitted",
    305 to "Dirty water tank is full",
    306 to "Station filter isn't fitted",
    307 to "The station has a problem",
    308 to "The robot can't reach its station",
    309 to "Station water is too hot",
    310 to "Station lid is open",
    311 to "Replace the dust bag",
    312 to "Dust bag is full",
    322 to "Clean water tank is empty or not fitted",
    323 to "Dirty water tank is full or not fitted",
    404 to "The robot is unavailable",
)

/** Codes 0 and 100 mean no fault. Codes of 1000 and up are progress notices, not faults. */
internal fun fault(code: Int): Fault? = if (code <= 0 || code == 100 || code >= 1000) null else Fault(code, faults[code] ?: "Problem code $code. Check the robot")
