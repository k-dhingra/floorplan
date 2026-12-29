package app.floorplan.core

// Generated from deebot-client util/continents.py. Anything not listed uses "ww".
private val regions = mapOf(
    "eu" to "AD AL AT AX BA BE BG BY CH CY CZ DE DK EE ES FI FO FR GB GG GI GR HR HU IE IM IS IT JE LI LT LU LV MC MD ME MK MT NL NO PL PT RO RS RU SE SI SJ SK SM UA VA",
    "na" to "AG AI AW BB BL BM BQ BS BZ CA CR CU CW DM DO GD GL GP GT HN HT JM KN KY LC MF MQ MS MX NI PA PM PR SV SX TC TT US VC VG VI",
    "as" to "AE AF AM AZ BD BH BN BT CC CX GE HK ID IL IN IO IQ IR JO JP KG KH KP KR KW KZ LA LB LK MM MN MO MV MY NP OM PH PK PS QA SA SG SY TH TJ TM TR TW UZ VN YE",
)

/** Ecovacs calls the United Kingdom "UK", not the ISO code "GB". */
internal fun ecovacsCountry(iso: String) = iso.trim().uppercase().let { if (it == "GB") "UK" else it }

fun Endpoints.Companion.forCountry(country: String): Endpoints {
    val iso = country.trim().uppercase()
    val china = iso == "CN"
    val region = regions.entries.firstOrNull { iso in it.value.split(" ") }?.key ?: "ww"
    val suffix = if (china) "" else "-$region"
    val site = ecovacsCountry(iso).lowercase()
    val tld = if (china) "cn" else "com"
    return Endpoints(
        portal = "https://portal$suffix.ecouser.net",
        login = "https://gl-$site-api.ecovacs.$tld",
        authCode = "https://gl-$site-openapi.ecovacs.$tld",
        history = "https://portal-$region.ecouser.net/app",
        directory = "https://api-app.${if (china) "cn" else "ww"}.ecouser.net/api/appsvr/service/list",
        mqttHost = "mq$suffix.ecouser.net", mqttPort = 443, mqttTls = true,
    )
}
