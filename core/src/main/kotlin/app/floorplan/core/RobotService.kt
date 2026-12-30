package app.floorplan.core

import kotlinx.coroutines.flow.StateFlow

sealed interface Session {
    data object Restoring : Session
    data object SignedOut : Session
    /** Ecovacs emailed a code; finish with [RobotService.verify]. */
    data class NeedsCode(val email: String) : Session
    data class SignedIn(val email: String, val country: String) : Session
    /** Saved login was rejected. Only a definite auth rejection leads here, never a network failure. */
    data class Expired(val email: String, val country: String) : Session
}

/** This phone's own link to Ecovacs. A dropped link must never be shown as "robot offline". */
sealed interface Link {
    data object Idle : Link
    data object Connecting : Link
    data object Live : Link
    data class Retrying(val attempt: Int, val nextAttemptAt: Long) : Link
    data object NoNetwork : Link
}

sealed interface Outcome {
    /** The robot acknowledged with code 0. */
    data object Done : Outcome
    data class Failed(val reason: Reason, val detail: String) : Outcome

    enum class Reason { NoNetwork, RobotOffline, NoReply, Rejected, Unsupported, NotSignedIn, WrongPassword, AlreadyAdded, UnknownEmail }
}

/** Written by the platform. Tokens and device id only; the password is never persisted. */
interface CredentialStore {
    suspend fun load(): SavedLogin?
    suspend fun save(login: SavedLogin?)
    /** Whether another profile on this phone holds this account. Two connections for one account would keep evicting each other. */
    suspend fun taken(uid: String): Boolean = false
    /** Random per install and permanent, so two phones never share an MQTT client id. */
    suspend fun deviceId(): String
}

data class SavedLogin(val email: String, val country: String, val uid: String, val accessToken: String, val portal: PortalLogin? = null)

/** What robot commands are signed with. It lasts about a week and is renewed from the account token. */
data class PortalLogin(val userId: String, val token: String, val renewAt: Long)

data class Endpoints(
    val portal: String, val login: String, val authCode: String, val history: String,
    /** Lists the hosts a robot needs to be told about when it is paired. */
    val directory: String,
    val mqttHost: String, val mqttPort: Int, val mqttTls: Boolean,
    /** Replaces the host each robot names for numbered commands. Only for tests. */
    val numbered: String? = null,
) {
    companion object
}

interface RobotService {
    val session: StateFlow<Session>
    val link: StateFlow<Link>
    val robots: StateFlow<List<Robot>>

    /** Restores the saved login, if any, and connects. */
    suspend fun start()
    suspend fun signIn(email: String, password: String, country: String): Outcome
    suspend fun verify(code: String): Outcome
    suspend fun resendCode(): Outcome
    suspend fun signOut()

    /** Has Ecovacs email a code for a forgotten password. Works signed in or out. */
    suspend fun sendResetCode(email: String, country: String): Outcome
    /** Sets the new password with that code. Signing in again with it is up to the caller. */
    suspend fun resetPassword(code: String, password: String): Outcome

    /** Called by the platform on connectivity changes and when the app is opened. */
    fun onNetwork(available: Boolean)
    fun onForeground()

    /** Gives a robot in setup mode its Wi-Fi details and adds it to this account. */
    suspend fun pair(ssid: String, password: String, joiner: HotspotJoiner, onStep: (PairStep) -> Unit): PairResult
    suspend fun rename(robot: RobotId, name: String): Outcome
    /** Removes the robot from this account. It must be paired again to come back. */
    suspend fun remove(robot: RobotId): Outcome

    /** Everything known about the robots right now, for the debugging record. */
    suspend fun snapshot(): String
    suspend fun refresh(robot: RobotId)
    /** The robot's settings are on screen. Reads them again unless that was done a moment ago. */
    fun onSettings(robot: RobotId)
    /** Reads the scenarios again, so one just made in ECOVACS HOME shows up. */
    suspend fun readScenarios(robot: RobotId)
    /**
     * Applies options, sets edge deep clean when given, then starts. If any step fails nothing
     * later is sent, so a clean never starts with the wrong options.
     */
    suspend fun clean(robot: RobotId, plan: CleanPlan): Outcome
    suspend fun goTo(robot: RobotId, point: Point): Outcome
    suspend fun act(robot: RobotId, action: Action): Outcome
    /** Sends the change, then re-reads the setting; [Outcome.Done] means the robot confirmed it. */
    suspend fun change(robot: RobotId, change: Change): Outcome
    suspend fun voiceLanguages(robot: RobotId): Result<List<VoiceLanguage>>
    suspend fun voices(robot: RobotId, language: String): Result<List<VoicePack>>
    /** A short recording of that voice, to play on this phone. */
    suspend fun voiceSample(pack: VoicePack): ByteArray?
    /** Asks Ecovacs whether there is newer firmware. Nothing is installed by asking. */
    suspend fun firmware(robot: RobotId): Result<Firmware>
    suspend fun history(robot: RobotId): Result<List<CleaningRecord>>
    /** The map of a past clean with its path, when this phone kept it. */
    suspend fun cleanMap(robot: RobotId, record: CleaningRecord): FloorMap?
    /** Ecovacs' own picture of a past clean, when there is one. */
    suspend fun cleanPicture(record: CleaningRecord): ByteArray?
}
