package app.floorplan

import app.floorplan.core.*
import java.text.DateFormat
import java.util.Date

val Robot.isOut get() = state.activity in setOf(Activity.Cleaning, Activity.Paused, Activity.Returning, Activity.WashingMop)
/** It has said what it is doing, and it is free to be sent somewhere. */
val Robot.ready get() = state.reach == Reach.Online && state.activity != null && !isOut
fun Robot.can(c: Capability) = c in capabilities
/** Asked, reachable as far as anyone knows, and still no word on what it is doing. */
val Robot.isSilent get() = asked && state.activity == null && state.reach != Reach.Offline
/** Like the activity's own label, but a robot drawing a map isn't cleaning. */
fun Robot.doing() = if (!state.mapping) state.activity.label() else if (state.activity == Activity.Paused) "Mapping paused" else "Mapping"
fun Activity?.label() = when (this) {
    Activity.Idle -> "Stopped"
    Activity.Cleaning -> "Cleaning"
    Activity.Paused -> "Paused"
    Activity.Returning -> "Returning to dock"
    Activity.Charging -> "Charging"
    Activity.Docked -> "On the dock"
    Activity.WashingMop -> "Washing mop pads"
    Activity.DryingMop -> "Drying mop pads"
    Activity.Emptying -> "Emptying dustbin"
    Activity.Error -> "Stopped with a problem"
    null -> "Checking status"
}

fun Suction.label() = when (this) { Suction.Quiet -> "Quiet"; Suction.Standard -> "Standard"; Suction.Max -> "Max"; Suction.MaxPlus -> "Max+" }
fun Water.label() = when (this) { Water.Low -> "Low"; Water.Medium -> "Medium"; Water.High -> "High"; Water.UltraHigh -> "Very high" }
fun Depth.label() = when (this) { Depth.Quick -> "Quick"; Depth.Standard -> "Standard"; Depth.Deep -> "Deep" }
fun Carpet.label() = when (this) { Carpet.Automatic -> "Automatic"; Carpet.Avoid -> "Go around"; Carpet.Include -> "Clean it" }
fun WorkMode.label() = when (this) {
    WorkMode.VacuumAndMop -> "Vacuum and mop"
    WorkMode.Vacuum -> "Vacuum"
    WorkMode.Mop -> "Mop"
    WorkMode.MopAfterVacuum -> "Vacuum, then mop"
}
fun Part.label() = when (this) {
    Part.MainBrush -> "Main brush"; Part.SideBrush -> "Side brush"; Part.Filter -> "Filter"
    Part.MopPads -> "Mop pads"; Part.DustBag -> "Dust bag"; Part.UnitCare -> "Sensors and contacts"
}

fun Outcome.Failed.explain() = when (reason) {
    Outcome.Reason.NoNetwork -> "This phone has no internet connection. Nothing was sent."
    Outcome.Reason.RobotOffline -> "The robot isn't connected to Wi-Fi. Check that it's switched on."
    Outcome.Reason.NoReply -> "The robot didn't answer. Check what it's doing before trying again."
    Outcome.Reason.Rejected -> if (detail.startsWith("it said OK, but")) "The robot said OK, but" + detail.removePrefix("it said OK, but") else "The robot refused: $detail"
    Outcome.Reason.Unsupported -> "This robot doesn't support that."
    Outcome.Reason.WrongPassword -> "Ecovacs says that email or password is wrong for this region."
    Outcome.Reason.NotSignedIn -> "Sign in again to continue."
    Outcome.Reason.AlreadyAdded -> "That account is already one of your profiles."
    Outcome.Reason.UnknownEmail -> "Ecovacs has no account with that email in this region. Check both."
}
/** For questions put to Ecovacs itself, where no robot is involved. */
fun Outcome.Failed.fromEcovacs() = when (reason) {
    Outcome.Reason.NoReply -> "Ecovacs didn't answer. Try again in a moment."
    Outcome.Reason.Rejected, Outcome.Reason.WrongPassword -> "Ecovacs replied: $detail"
    else -> explain()
}

fun duration(seconds: Int): String {
    val minutes = seconds / 60
    return if (minutes < 60) "$minutes min" else "${minutes / 60} h ${minutes % 60} min"
}
fun clock(at: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
fun day(at: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(at))

/** What the robot is doing in one line, and whether it needs attention. */
fun Robot.status(link: Link): Pair<String, Boolean> {
    val charge = state.battery?.let { ", $it%" }.orEmpty()
    return when {
        link is Link.NoNetwork -> "This phone is offline" to true
        state.fault != null -> state.fault!!.message to true
        state.reach == Reach.Offline -> "Not connected to Wi-Fi" + state.lastHeardAt?.let { " since ${clock(it)}" }.orEmpty() to true
        isSilent -> "Not answering" to true
        link is Link.Retrying -> "Reconnecting to Ecovacs" to false
        lastSeen != null -> "Checking status. Last seen: ${lastSeen!!.activity.label().lowercase()}" + lastSeen!!.battery?.let { ", $it%" }.orEmpty() to false
        else -> doing() + charge to false
    }
}
