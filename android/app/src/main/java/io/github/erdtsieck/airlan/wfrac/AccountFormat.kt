package io.github.erdtsieck.airlan.wfrac

/**
 * How a unit wants its write commands. Reading is the same on all firmware.
 *
 * [V2] ("account management V2", module firmware from November 2026) sends setAirconStat,
 * updateAccountInfo and deleteAccountInfo with apiVer "2.0" and the unit's own MAC, which is
 * its airconId, as the account. Every client of the unit, Smart M-Air included, shares that
 * one account, so it is never deleted and there are no slots to run out of. Firmware from
 * then on refuses the [V1] form. See par. 2.5 of the WF-RAC module reference in
 * blues-sechseck/Mitsubishi-WF-RAC-Integration.
 */
enum class AccountFormat(
    val apiVer: String,
    /** How long the unit reports its write lock after a write. */
    val writeLockS: Int,
) {
    V1("1.0", WRITE_LOCK_S),
    V2("2.0", 1);

    val other get() = if (this == V1) V2 else V1

    companion object {
        /** The model group the official app treats as ZT, which it judges by the wireless version. */
        private const val ZT = 3

        /** The rule the official app applies to the versions getAirconStat reports ("010", "142"). */
        fun of(modelNrRaw: Int, wireless: String?, mcu: String?): AccountFormat {
            val v2 = if (modelNrRaw == ZT) {
                (wireless?.toIntOrNull() ?: 0) >= 40
            } else {
                mcu?.toIntOrNull().let { it != null && (it in 140..199 || it in 220..299) }
            }
            return if (v2) V2 else V1
        }
    }
}
