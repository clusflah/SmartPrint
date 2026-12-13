package com.smartprint.app.protocol

/**
 * Parses IEEE 1284 Device ID strings returned by USB Printer Class (GET_DEVICE_ID)
 * or IPP `printer-device-id` / mDNS `usb_*` fields.
 *
 * Example:
 * "MFG:Hewlett-Packard;MDL:HP LaserJet Pro M404dn;CMD:PJL,PCLXL,PCL,PDF,POSTSCRIPT,PWGRASTER;CLS:PRINTER;"
 */
data class Ieee1284DeviceId(
    val raw: String,
    val manufacturer: String?,
    val model: String?,
    val commandSets: List<String>,
    val description: String?,
    val serialNumber: String?,
    val fields: Map<String, String>
) {
    fun supportsCommand(vararg keywords: String): Boolean {
        val upperCmds = commandSets.map { it.uppercase() }
        return keywords.any { kw ->
            val target = kw.uppercase()
            upperCmds.any { it == target || it.contains(target) }
        }
    }
}

object Ieee1284Parser {

    fun parse(rawInput: String?): Ieee1284DeviceId? {
        if (rawInput.isNullOrBlank()) return null
        val cleaned = rawInput.trim().trim('\u0000')
        if (cleaned.isEmpty()) return null

        val fields = linkedMapOf<String, String>()
        cleaned.split(';').forEach { entry ->
            val colonIdx = entry.indexOf(':')
            if (colonIdx > 0) {
                val key = entry.substring(0, colonIdx).trim().uppercase()
                val value = entry.substring(colonIdx + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    fields[key] = value
                }
            }
        }

        val mfg = fields["MFG"] ?: fields["MANUFACTURER"]
        val mdl = fields["MDL"] ?: fields["MODEL"]
        val cmdRaw = fields["CMD"] ?: fields["COMMAND SET"] ?: ""
        val cmds = cmdRaw.split(',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val des = fields["DES"] ?: fields["DESCRIPTION"]
        val sn = fields["SN"] ?: fields["SERN"] ?: fields["SERIALNUMBER"]

        return Ieee1284DeviceId(
            raw = cleaned,
            manufacturer = mfg,
            model = mdl,
            commandSets = cmds,
            description = des,
            serialNumber = sn,
            fields = fields
        )
    }
}
