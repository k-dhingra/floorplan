package app.floorplan.core

/** What one model offers. An empty list means it has no such choice. */
internal class ModelInfo(val suctions: List<Suction>, val waters: List<Water>, val modes: List<WorkMode>, val v2: Boolean)

private val known: Map<String, ModelInfo> by lazy {
    fun <T> pick(all: List<T>, digits: String) = digits.mapNotNull { all.getOrNull(it - '0') }
    ModelInfo::class.java.getResourceAsStream("/models.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { line ->
        val (id, suction, water, mode, v2) = line.split(' ')
        id to ModelInfo(pick(Suction.entries, suction), pick(Water.entries, water), pick(WorkMode.entries, mode), v2 == "1")
    }
}

/** Models nobody has documented fall back to every choice; the robot's own replies still decide which groups appear. */
internal fun modelInfo(clazz: String): ModelInfo = known[clazz] ?: ModelInfo(Suction.entries, Water.entries, WorkMode.entries, false)

private val stations: Map<String, String> by lazy {
    ModelInfo::class.java.getResourceAsStream("/stations.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { it.substringBefore(' ') to it.substringAfter(' ') }
}

/** Every DEEBOT N20 variant. */
internal val n20s = setOf("kr0277", "edoodo", "m17zko", "p1wg05", "3gwbbm", "53qyvr", "va8ygm", "xw7zp9", "buom7k", "i35yb6", "9kpees", "aavvfb", "c8gerr", "qhe2o2", "p0l0af", "gwtll7", "zgsvkq", "ruhc0q", "yinacl", "7piq03")

/** Models expected to keep scenarios, so silence about them is worth telling. */
internal fun hasScenarios(clazz: String) = clazz in n20s || stations[clazz] == "full"

/**
 * What this model's hardware rules out. Robots answer questions about parts they don't have: an N20 reports a
 * mop washing interval. So an answer only counts when the hardware is there. Unknown models are taken at their word.
 */
internal fun missingFrom(clazz: String): Set<Capability> {
    val empties = setOf(Capability.EmptyDustbin, Capability.AutoEmpty)
    val pads = setOf(Capability.WashMop, Capability.DryMop, Capability.DryingDuration, Capability.WashInterval)
    val station = when (stations[clazz]) { "none" -> empties + pads; "empty" -> pads; "pads" -> empties; else -> emptySet() }
    // One fixed mop pad, no obstacle sensor, and voice control only through Alexa or Google.
    return if (clazz in n20s) station + setOf(Capability.EdgeDeepClean, Capability.WorkMode, Capability.ObstacleDetection, Capability.VoiceAssistant, Capability.CarpetCare) else station
}
