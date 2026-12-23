package org.freenet.androidnode

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

internal enum class DappAlertMode(val wireValue: String) {
    Generic("generic"),
    TerraFlux("terraflux"),
    ;

    companion object {
        fun fromWire(value: String?): DappAlertMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: Generic
    }
}

internal data class DappAlertRule(
    val id: String,
    val name: String,
    val url: String,
    val contractId: String,
    val mode: DappAlertMode = DappAlertMode.Generic,
    val enabled: Boolean = true,
    val cooldownMinutes: Int = 10,
    val nationId: Int = 5, // Italy (IT) default matching TerraFlux country table
    val nationCode: String = "IT",
    val notifyDefense: Boolean = true,
    val notifyVotes: Boolean = true,
    val notifyTeam: Boolean = true,
    val notifyAttack: Boolean = false,
)

internal data class DappAlertSettings(
    val masterEnabled: Boolean = false,
    val rules: List<DappAlertRule> = emptyList(),
)

/**
 * Common TerraFlux nation IDs matching `terraflux_common::countries::COUNTRIES`.
 * Users can also enter any numeric NationId (0..200) directly if theirs is not in the quick list.
 */
internal data class TerraFluxFlagOption(
    val id: Int,
    val code: String,
    val label: String,
)

internal object TerraFluxFlags {
    val quickOptions: List<TerraFluxFlagOption> = listOf(
        TerraFluxFlagOption(0, "US", "United States (US)"),
        TerraFluxFlagOption(1, "CN", "China (CN)"),
        TerraFluxFlagOption(2, "IN", "India (IN)"),
        TerraFluxFlagOption(3, "BR", "Brazil (BR)"),
        TerraFluxFlagOption(4, "DE", "Germany (DE)"),
        TerraFluxFlagOption(5, "IT", "Italy (IT)"),
        TerraFluxFlagOption(6, "FR", "France (FR)"),
        TerraFluxFlagOption(7, "GB", "United Kingdom (GB)"),
        TerraFluxFlagOption(8, "JP", "Japan (JP)"),
        TerraFluxFlagOption(9, "KR", "South Korea (KR)"),
        TerraFluxFlagOption(10, "ES", "Spain (ES)"),
        TerraFluxFlagOption(11, "RU", "Russia (RU)"),
        TerraFluxFlagOption(12, "UA", "Ukraine (UA)"),
        TerraFluxFlagOption(13, "TR", "Turkey (TR)"),
        TerraFluxFlagOption(14, "AR", "Argentina (AR)"),
        TerraFluxFlagOption(15, "MX", "Mexico (MX)"),
        TerraFluxFlagOption(16, "CA", "Canada (CA)"),
        TerraFluxFlagOption(17, "AU", "Australia (AU)"),
        TerraFluxFlagOption(18, "SA", "Saudi Arabia (SA)"),
        TerraFluxFlagOption(19, "IR", "Iran (IR)"),
        TerraFluxFlagOption(20, "PL", "Poland (PL)"),
        TerraFluxFlagOption(21, "NL", "Netherlands (NL)"),
        TerraFluxFlagOption(22, "CH", "Switzerland (CH)"),
        TerraFluxFlagOption(23, "SE", "Sweden (SE)"),
    )

    fun findByCode(code: String): TerraFluxFlagOption? {
        val norm = code.trim().uppercase(Locale.US)
        return quickOptions.firstOrNull { it.code == norm }
    }
}

internal object DappAlertPrefs {
    private const val PREFS = "freenet_dapp_alerts"
    private const val KEY_MASTER_ENABLED = "master_enabled"
    private const val KEY_RULES_JSON = "rules_json"

    private val CONTRACT_PATH_REGEX = Regex(
        """/v1/contract/web/([1-9A-HJ-NP-Za-km-z]{32,64})(?:/|$|[?#])""",
    )

    fun extractContractId(rawUrlOrId: String): String? {
        val trimmed = rawUrlOrId.trim()
        if (trimmed.isEmpty()) return null
        if (FreenetOpenLink.isValidContractId(trimmed)) return trimmed
        val local = FreenetOpenLink.toLocalUrl(trimmed) ?: trimmed
        val match = CONTRACT_PATH_REGEX.find(local) ?: return null
        val candidate = match.groupValues[1]
        return if (FreenetOpenLink.isValidContractId(candidate)) candidate else null
    }

    fun normalizeOpenUrl(rawUrl: String, contractId: String, mode: DappAlertMode, nationCode: String): String {
        val trimmed = rawUrl.trim()
        val base = when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") ->
                FreenetOpenLink.normalizeContractUrl(FreenetOpenLink.toLocalUrl(trimmed) ?: trimmed)
            else -> "http://127.0.0.1:7509/v1/contract/web/$contractId/"
        }
        if (mode == DappAlertMode.TerraFlux && nationCode.isNotBlank() && !base.contains("#")) {
            return "$base#flag=${nationCode.trim().uppercase(Locale.US)}"
        }
        return base
    }

    fun load(context: Context): DappAlertSettings {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val enabled = sp.getBoolean(KEY_MASTER_ENABLED, false)
        val raw = sp.getString(KEY_RULES_JSON, null)
        return DappAlertSettings(
            masterEnabled = enabled,
            rules = decodeRules(raw),
        )
    }

    fun save(context: Context, settings: DappAlertSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MASTER_ENABLED, settings.masterEnabled)
            .putString(KEY_RULES_JSON, encodeRules(settings.rules))
            .apply()
    }

    fun newRuleId(): String = UUID.randomUUID().toString().take(8)

    fun encodeRules(rules: List<DappAlertRule>): String {
        val arr = JSONArray()
        for (rule in rules) {
            arr.put(
                JSONObject().apply {
                    put("id", rule.id)
                    put("name", rule.name)
                    put("url", rule.url)
                    put("contractId", rule.contractId)
                    put("mode", rule.mode.wireValue)
                    put("enabled", rule.enabled)
                    put("cooldownMinutes", rule.cooldownMinutes.coerceIn(1, 1440))
                    put("nationId", rule.nationId.coerceIn(0, 255))
                    put("nationCode", rule.nationCode)
                    put("notifyDefense", rule.notifyDefense)
                    put("notifyVotes", rule.notifyVotes)
                    put("notifyTeam", rule.notifyTeam)
                    put("notifyAttack", rule.notifyAttack)
                },
            )
        }
        return arr.toString()
    }

    fun decodeRules(raw: String?): List<DappAlertRule> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val contractId = obj.optString("contractId").trim()
                    if (!FreenetOpenLink.isValidContractId(contractId)) continue
                    val id = obj.optString("id").ifBlank { "rule-$i" }
                    val name = obj.optString("name").ifBlank { contractId.take(10) }
                    val mode = DappAlertMode.fromWire(obj.optString("mode"))
                    val nationCode = obj.optString("nationCode", "IT")
                    val url = obj.optString("url").ifBlank {
                        normalizeOpenUrl("", contractId, mode, nationCode)
                    }
                    add(
                        DappAlertRule(
                            id = id,
                            name = name,
                            url = url,
                            contractId = contractId,
                            mode = mode,
                            enabled = obj.optBoolean("enabled", true),
                            cooldownMinutes = obj.optInt("cooldownMinutes", 10).coerceIn(1, 1440),
                            nationId = obj.optInt("nationId", 5).coerceIn(0, 255),
                            nationCode = nationCode,
                            notifyDefense = obj.optBoolean("notifyDefense", true),
                            notifyVotes = obj.optBoolean("notifyVotes", true),
                            notifyTeam = obj.optBoolean("notifyTeam", true),
                            notifyAttack = obj.optBoolean("notifyAttack", false),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun toWatcherConfigJson(settings: DappAlertSettings, websocketPort: Int): String {
        val root = JSONObject()
        root.put("websocketPort", websocketPort)
        val arr = JSONArray()
        if (settings.masterEnabled) {
            for (rule in settings.rules.filter { it.enabled }) {
                arr.put(
                    JSONObject().apply {
                        put("id", rule.id)
                        put("name", rule.name)
                        put("url", rule.url)
                        put("contractId", rule.contractId)
                        put("mode", rule.mode.wireValue)
                        put("enabled", true)
                        put("cooldownSeconds", (rule.cooldownMinutes.coerceIn(1, 1440) * 60L))
                        put("nationId", rule.nationId.coerceIn(0, 255))
                        put("nationCode", rule.nationCode)
                        put("notifyDefense", rule.notifyDefense)
                        put("notifyVotes", rule.notifyVotes)
                        put("notifyTeam", rule.notifyTeam)
                        put("notifyAttack", rule.notifyAttack)
                    },
                )
            }
        }
        root.put("rules", arr)
        return root.toString()
    }
}
