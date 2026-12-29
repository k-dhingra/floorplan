package app.floorplan.core

/**
 * Contract between the Ecovacs protocol layer and the UI.
 *
 * Null always means "the robot has not told us", never "off" or "zero". The UI hides or marks
 * a control as unavailable instead of inventing a value.
 */

data class RobotId(val did: String)

data class Robot(
    val id: RobotId,
    val name: String,
    val model: String,
    /** Ecovacs device class: p1jij8 = T20 Omni, vi829v = Ozmo 920. */
    val deviceClass: String,
    val capabilities: Set<Capability>,
    val state: RobotState = RobotState(),
    val map: FloorMap? = null,
    /** Ecovacs' product photo for this model. */
    val photo: String? = null,
    /** The choices this model has, weakest first. */
    val suctions: List<Suction> = Suction.entries,
    val waters: List<Water> = Water.entries,
    val modes: List<WorkMode> = WorkMode.entries,
    /** Everything has been asked once, so anything still missing is not on its way. */
    val asked: Boolean = false,
    /** Quick, standard and deep, where the model has them. */
    val depths: List<Depth> = emptyList(),
    /** From before the app was opened. Null once the robot has said something itself. */
    val lastSeen: LastSeen? = null,
)

/** Added only after a robot answers the matching read command successfully. */
enum class Capability {
    Rooms, Zones, GoToPoint, Housekeeper, EdgeDeepClean, WorkMode, CleanDepth, CleanCount, Suction, Water,
    MultiMap, EditBoundaries, MergeRooms, SavedScenarios, RoomPreferences,
    EmptyDustbin, AutoEmpty, WashMop, DryMop, DryingDuration, WashInterval,
    ContinuousCleaning, CarpetBoost, ObstacleDetection, ChildLock, VoiceAssistant, VoiceReports,
    SeveralZones, RoomCare, CarpetCare, HotWash, VoicePacks, UpdateFirmware,
    Volume, DoNotDisturb, Schedules, AutoUpdate, Consumables, History, Totals, Network, Locate, Relocate, RoomPasses, EditRooms, SwitchMap, QuickMap,
}

enum class Activity { Idle, Cleaning, Paused, Returning, Charging, Docked, WashingMop, DryingMop, Emptying, Error }

/** Reachability of the robot itself, separate from this phone's link to the cloud. */
enum class Reach { Unknown, Online, Offline }

data class RobotState(
    val reach: Reach = Reach.Unknown,
    /** Epoch millis of the last message actually received from this robot. */
    val lastHeardAt: Long? = null,
    val activity: Activity? = null,
    val battery: Int? = null,
    val charging: Boolean? = null,
    val fault: Fault? = null,
    val job: Job? = null,
    val settings: Settings = Settings(),
    val consumables: List<Consumable> = emptyList(),
    val totals: Totals? = null,
    val schedules: List<Schedule> = emptyList(),
    /** What the robot said when it was asked for its schedules and gave none. Null when it answered. */
    val schedulesUnread: String? = null,
    /** Its last list as it was, and the last change sent, to find out why one won't save. */
    val schedulesRaw: String? = null,
    val scheduleSent: String? = null,
    /** Of every saved map, not only the one in use. */
    val scenarios: List<Scenario> = emptyList(),
    /** Listed too, but marked by the robot as not valid or without anything to clean. */
    val scenariosOff: List<Scenario> = emptyList(),
    /** Why a robot that should have scenarios didn't list them. Null when it answered. */
    val scenariosUnread: String? = null,
    /** Every way it was last asked for scenarios with its answer as it was, a line each, to find out why one is missing. */
    val scenariosRaw: String? = null,
    /** What ECOVACS HOME and the robot said to each other about scenarios while this app was listening, word for word. */
    val scenariosHeard: String? = null,
    val network: Network? = null,
    val firmware: String? = null,
    val mopAttached: Boolean? = null,
    /** Known even while there is no map to draw. */
    val maps: List<SavedMap> = emptyList(),
    /** Why the map couldn't be read. Null once it was, or when the robot says it has none. */
    val mapUnread: String? = null,
    /** Out drawing a new map rather than cleaning. */
    val mapping: Boolean = false,
    val voice: Voice? = null,
    val update: Update? = null,
)

/** The voice the robot speaks with. */
data class Voice(val id: String?, val language: String?, val on: Boolean, val download: Download? = null)
/** [percent] is null when the robot doesn't say. */
data class Download(val voiceId: String?, val stage: Stage, val percent: Int?) { enum class Stage { Running, Done, Failed } }
data class VoiceLanguage(val code: String, val name: String)
/** One voice Ecovacs offers for a model. The robot fetches it by itself from [url]. */
data class VoicePack(val id: String, val language: String, val name: String, val about: String?, val url: String, val md5: String, val bytes: Int, val sample: String?)

/** A firmware update under way or just over. Null while there is nothing to tell. */
data class Update(val stage: Stage, val percent: Int?) { enum class Stage { Downloading, Installing, Done, Failed } }
/** What Ecovacs has for a robot. [version] is null when it already has the newest. */
data class Firmware(val version: String?, val notes: String?)

data class Fault(val code: Int, val message: String)
data class Job(val areaM2: Int?, val seconds: Int?, val kind: String?)
data class Totals(val areaM2: Int, val seconds: Long, val runs: Int)
data class Network(val ip: String?, val ssid: String?, val rssi: Int?)
data class Consumable(val part: Part, val percentLeft: Int, val minutesLeft: Int?)
enum class Part { MainBrush, SideBrush, Filter, MopPads, DustBag, UnitCare }

enum class Suction { Quiet, Standard, Max, MaxPlus }
enum class Water { Low, Medium, High, UltraHigh }
/** How closely the robot covers the floor. ECOVACS HOME calls this cleaning efficiency, and the first one fast. */
enum class Depth { Quick, Standard, Deep }
/** What to do on meeting a carpet, in the order the robot numbers them. */
enum class Carpet { Automatic, Avoid, Include }
enum class WorkMode { VacuumAndMop, Vacuum, Mop, MopAfterVacuum }

data class Settings(
    val suction: Suction? = null,
    val water: Water? = null,
    val workMode: WorkMode? = null,
    val depth: Depth? = null,
    val passes: Int? = null,
    val edgeDeepClean: Boolean? = null,
    val roomPreferences: Boolean? = null,
    val continuousCleaning: Boolean? = null,
    val carpetBoost: Boolean? = null,
    val obstacleDetection: Boolean? = null,
    val childLock: Boolean? = null,
    val voiceAssistant: Boolean? = null,
    val voiceReports: Boolean? = null,
    val autoUpdate: Boolean? = null,
    val volume: Int? = null,
    val volumeMax: Int? = null,
    val autoEmpty: Boolean? = null,
    val washIntervalMinutes: Int? = null,
    val dryingHours: Int? = null,
    val doNotDisturb: QuietHours? = null,
    /** Keeps a map for each floor instead of only the latest. */
    val multiMap: Boolean? = null,
    val carpet: Carpet? = null,
    val hotWash: Boolean? = null,
)

/** Null times: this robot does not say what they are. */
data class QuietHours(val enabled: Boolean, val start: String?, val end: String?)
data class Schedule(
    val id: String, val enabled: Boolean, val hour: Int, val minute: Int,
    /** Monday first; all false means once. */
    val days: List<Boolean>, val roomIds: List<Int>,
    /** The map its rooms belong to, when the robot says. */
    val mapId: String? = null,
    /** Set when it cleans something other than the whole home or chosen rooms. */
    val other: OtherClean? = null,
    /** Not 0 when the robot says it won't run this; see [Invalid]. */
    val state: Int = 0,
) {
    /** Why the robot won't run it. The numbers and their meaning are from the official app. */
    val invalid get() = when (state) { 0 -> null; 1, 3 -> Invalid.OtherMap; 2 -> Invalid.RoomsChanged; 6 -> Invalid.AdvancedModeOff; 7 -> Invalid.ScenarioChanged; else -> Invalid.Unknown }
    enum class Invalid { OtherMap, RoomsChanged, AdvancedModeOff, ScenarioChanged, Unknown }
}
/** Content this app does not know is kept as it is. [kind] is empty when the robot didn't say what it cleans. [value] is a scenario's id. */
data class OtherClean(val kind: String, val value: String?, val name: String? = null) {
    val isScenario get() = kind == SCENARIO
    companion object { const val SCENARIO = "qcClean"; fun of(s: Scenario) = OtherClean(SCENARIO, s.id, s.name) }
}
/** A clean set up in ECOVACS HOME and kept on the robot. [mapId] is null when it fits any map. */
data class Scenario(val id: String, val name: String, val mapId: String?)

data class CleaningRecord(
    val id: String, val startedAt: Long, val seconds: Int, val areaM2: Int,
    val imageUrl: String?, val finished: Boolean?,
    /** Kept on this phone with its map and path. */
    val hasMap: Boolean = false,
    /** False when the app only met it afterwards; [startedAt] is then the latest it can have been. */
    val exact: Boolean = true,
)

/** Robot coordinates in millimetres, y up, origin at the dock. */
data class Point(val x: Float, val y: Float)
data class Pose(val x: Float, val y: Float, val degrees: Float)
data class Zone(val left: Float, val top: Float, val right: Float, val bottom: Float)
data class RoomArea(val id: Int, val name: String, val outline: List<Point>, val care: RoomCare? = null)
/** How one room is cleaned while each room uses its own settings. */
data class RoomCare(val passes: Int, val suction: Suction, val water: Water)
enum class BoundaryKind { NoGo, NoMop }
/** Two points are a wall; four or more are a closed area. */
data class Boundary(val id: Int, val kind: BoundaryKind, val points: List<Point>)
/** Robots keep three maps. A fourth is temporary: the next new map takes its place. */
data class SavedMap(val id: String, val name: String, val active: Boolean, val temporary: Boolean = false)

data class FloorMap(
    val id: String,
    val maps: List<SavedMap>,
    val raster: Raster?,
    val rooms: List<RoomArea>,
    val boundaries: List<Boundary>,
    val dock: Pose?,
    val robot: Pose?,
    val trace: List<Point>,
    val rotation: Int = 0,
    /** This phone's copy from last time, shown until the robot sends its own. */
    val remembered: Boolean = false,
)

/** One byte per cell: 0 unknown, 1 floor, 2 wall, 3 carpet. Row 0 is the lowest y. */
class Raster(val width: Int, val height: Int, val originX: Float, val originY: Float, val cellMm: Float, val cells: ByteArray)

/** What to clean. Edge deep clean is an option on every selection, not a separate mode. */
sealed interface Selection {
    data object WholeHome : Selection
    data object Housekeeper : Selection
    data class Rooms(val ids: List<Int>) : Selection
    data class Zones(val zones: List<Zone>) : Selection
    data class Saved(val scenario: Scenario) : Selection
}

data class CleanPlan(
    val selection: Selection,
    val workMode: WorkMode? = null,
    val suction: Suction? = null,
    val water: Water? = null,
    /** Null leaves the robot's own number of whole-home passes alone. */
    val passes: Int? = 1,
    val edgeDeepClean: Boolean? = null,
    val depth: Depth? = null,
)

sealed interface Change {
    data class SetSuction(val v: Suction) : Change
    data class SetWater(val v: Water) : Change
    data class SetWorkMode(val v: WorkMode) : Change
    data class SetDepth(val v: Depth) : Change
    data class SetPasses(val v: Int) : Change
    data class SetEdgeDeepClean(val on: Boolean) : Change
    data class SetRoomPreferences(val on: Boolean) : Change
    data class SetContinuousCleaning(val on: Boolean) : Change
    data class SetCarpetBoost(val on: Boolean) : Change
    data class SetObstacleDetection(val on: Boolean) : Change
    data class SetChildLock(val on: Boolean) : Change
    data class SetVoiceAssistant(val on: Boolean) : Change
    data class SetVoiceReports(val on: Boolean) : Change
    data class SetAutoUpdate(val on: Boolean) : Change
    data class SetVolume(val v: Int) : Change
    data class SetAutoEmpty(val on: Boolean) : Change
    data class SetWashInterval(val minutes: Int) : Change
    data class SetDryingHours(val hours: Int) : Change
    data class SetDoNotDisturb(val v: QuietHours) : Change
    data class ResetConsumable(val part: Part) : Change
    data class UseMap(val mapId: String) : Change
    data class RenameMap(val mapId: String, val name: String) : Change
    data class DeleteMap(val mapId: String) : Change
    /** Keeps the temporary map in place of a saved one, which is lost. */
    data class ReplaceMap(val temporaryId: String, val oldId: String) : Change
    data class SetMultiMap(val on: Boolean) : Change
    data class AddBoundary(val kind: BoundaryKind, val points: List<Point>) : Change
    data class RemoveBoundary(val boundary: Boundary) : Change
    data class MergeRooms(val ids: List<Int>) : Change
    data class SetRoomCare(val id: Int, val care: RoomCare) : Change
    data class SetCarpet(val v: Carpet) : Change
    data class SetHotWash(val on: Boolean) : Change
    /** Has the robot fetch and use this voice. */
    data class UseVoice(val pack: VoicePack) : Change
    data class RenameRoom(val id: Int, val name: String) : Change
    data class SplitRoom(val id: Int, val from: Point, val to: Point) : Change
    /** An empty id adds a new schedule. */
    data class SaveSchedule(val schedule: Schedule) : Change
    data class DeleteSchedule(val id: String) : Change
}

enum class Action { Pause, Resume, Stop, Dock, Locate, EmptyDustbin, WashMop, StopWashMop, DryMop, StopDryMop, Relocate, QuickMap, UpdateFirmware }
